//! MediaPipe Face Mesh aperture readout and the model contract that gates it, mirroring the Kotlin
//! `MediaPipeAperture` and `MediaPipeFaceMeshContract` operation for operation in `f32`.

use crate::channel::Channel;
use crate::types::{ImageEstimator, ImageObservation, Landmark};

/// One inspected Face Landmarker model and the facts the aperture readout depends on.
#[derive(Debug, PartialEq, Eq)]
pub struct VerifiedModel {
    pub model_sha256: &'static str,
    pub landmark_count: usize,
    pub landmark_input_square_px: u32,
}

/// `face_landmarker.task` float16 v1; the same single entry as the Kotlin contract.
const FACE_LANDMARKER_FLOAT16_V1: VerifiedModel = VerifiedModel {
    model_sha256: "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff",
    landmark_count: 478,
    landmark_input_square_px: 256,
};

const VERIFIED: [&VerifiedModel; 1] = [&FACE_LANDMARKER_FLOAT16_V1];

/// The verified model for `estimator`, or `None` (fail closed) unless the hash is known and on the
/// list and the input is known not to be mirrored before inference.
pub fn verified_model_for(estimator: Option<&ImageEstimator>) -> Option<&'static VerifiedModel> {
    let estimator = estimator?;
    if estimator.mirrored_before_inference != Some(false) {
        return None;
    }
    let hash = estimator.model_sha256.as_deref()?.to_ascii_lowercase();
    VERIFIED
        .iter()
        .copied()
        .find(|model| model.model_sha256 == hash)
}

struct Aperture {
    width: (usize, usize),
    gap: (usize, usize),
    second_gap: Option<(usize, usize)>,
    direction: f32,
}

// Label sides follow MediaPipe's anatomical topology on unmirrored estimator input.
const LEFT_EYE: Aperture = Aperture {
    width: (263, 362),
    gap: (387, 373),
    second_gap: Some((385, 380)),
    direction: -1.0,
};
const RIGHT_EYE: Aperture = Aperture {
    width: (33, 133),
    gap: (160, 144),
    second_gap: Some((158, 153)),
    direction: -1.0,
};
const LIPS: Aperture = Aperture {
    width: (61, 291),
    gap: (13, 14),
    second_gap: None,
    direction: 1.0,
};

/// Reads one aperture, or `None` when the input has no image, the landmark count differs from the
/// verified topology, the channel has no aperture, or an endpoint is missing or outside the image.
pub fn read(
    image: Option<&ImageObservation>,
    channel: Channel,
    model: &VerifiedModel,
) -> Option<f32> {
    let image = image?;
    if image.landmarks.len() != model.landmark_count {
        return None;
    }
    let aperture = match channel.name() {
        "eyeBlinkLeft" => &LEFT_EYE,
        "eyeBlinkRight" => &RIGHT_EYE,
        "jawOpen" => &LIPS,
        _ => return None,
    };
    ratio(image, aperture)
}

fn ratio(image: &ImageObservation, aperture: &Aperture) -> Option<f32> {
    let width = distance_px(image, aperture.width)?;
    let first_gap = distance_px(image, aperture.gap)?;
    let second_gap = match aperture.second_gap {
        Some(endpoints) => distance_px(image, endpoints)?,
        None => first_gap,
    };
    (width >= 1.0).then(|| aperture.direction * (first_gap + second_gap) / (2.0 * width))
}

fn distance_px(image: &ImageObservation, (first, second): (usize, usize)) -> Option<f32> {
    let a = image.landmarks.get(first)?;
    let b = image.landmarks.get(second)?;
    if !in_image(a) || !in_image(b) {
        return None;
    }
    // Kotlin multiplies by the Int size, which converts to the nearest Float exactly like `as f32`.
    let dx = (a.x - b.x) * image.width as f32;
    let dy = (a.y - b.y) * image.height as f32;
    Some((dx * dx + dy * dy).sqrt())
}

fn in_image(point: &Landmark) -> bool {
    (0.0..=1.0).contains(&point.x) && (0.0..=1.0).contains(&point.y)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn estimator(hash: Option<&str>, mirrored: Option<bool>) -> ImageEstimator {
        ImageEstimator {
            model_sha256: hash.map(str::to_owned),
            mirrored_before_inference: mirrored,
            input_width: 640,
            input_height: 480,
        }
    }

    fn image_with(points: &[(usize, f32, f32)]) -> ImageObservation {
        let mut landmarks = vec![Landmark { x: 0.5, y: 0.5 }; 478];
        for &(index, x, y) in points {
            landmarks[index] = Landmark { x, y };
        }
        ImageObservation {
            landmarks,
            width: 640,
            height: 480,
        }
    }

    fn jaw() -> Channel {
        Channel::from_name("jawOpen").expect("channel")
    }

    #[test]
    fn contract_fails_closed_unless_hash_and_orientation_are_known() {
        let hash = FACE_LANDMARKER_FLOAT16_V1.model_sha256;
        assert!(verified_model_for(Some(&estimator(Some(hash), Some(false)))).is_some());
        let upper = hash.to_ascii_uppercase();
        assert!(verified_model_for(Some(&estimator(Some(&upper), Some(false)))).is_some());
        assert!(verified_model_for(Some(&estimator(None, Some(false)))).is_none());
        assert!(verified_model_for(Some(&estimator(Some(hash), None))).is_none());
        assert!(verified_model_for(Some(&estimator(Some(hash), Some(true)))).is_none());
        assert!(verified_model_for(Some(&estimator(Some(&"0".repeat(64)), Some(false)))).is_none());
        assert!(verified_model_for(None).is_none());
    }

    /// Lips 100 px wide with a 20 px gap read 0.2; the second gap repeats the first.
    #[test]
    fn lip_aperture_is_gap_over_width_in_pixels() {
        let image = image_with(&[
            (61, 0.4, 0.5),
            (291, 0.4 + 100.0 / 640.0, 0.5),
            (13, 0.5, 0.5),
            (14, 0.5, 0.5 + 20.0 / 480.0),
        ]);
        let value = read(Some(&image), jaw(), &FACE_LANDMARKER_FLOAT16_V1).expect("aperture");
        assert!((value - 0.2).abs() < 1e-5, "{value}");
    }

    #[test]
    fn missing_or_unusable_geometry_abstains() {
        let model = &FACE_LANDMARKER_FLOAT16_V1;
        assert_eq!(read(None, jaw(), model), None);
        let mut short = image_with(&[]);
        short.landmarks.pop();
        assert_eq!(read(Some(&short), jaw(), model), None);
        let outside = image_with(&[(13, 1.5, 0.5)]);
        assert_eq!(read(Some(&outside), jaw(), model), None);
        // Every point at the image centre gives a zero-pixel width, which is below 1 px.
        assert_eq!(read(Some(&image_with(&[])), jaw(), model), None);
        let brow = Channel::from_name("browInnerUp").expect("channel");
        assert_eq!(read(Some(&image_with(&[])), brow, model), None);
    }
}
