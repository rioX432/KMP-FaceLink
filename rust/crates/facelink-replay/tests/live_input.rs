//! `facelink-live-smoother-replay/1`: malformed input and configurations the Kotlin `SmoothingConfig`
//! constructors refuse must fail before any output exists.

const SHA: &str = "0123456789abcdef0123456789abcdef01234567";
const KALMAN: &str =
    r#"{"type":"KALMAN","process_noise":0.001,"measurement_noise":0.1,"prediction_frames":"0"}"#;

fn header(smoothing: &str) -> String {
    format!(
        r#"{{"kind":"header","schema_version":"facelink-live-smoother-replay/1","fixture_id":"f","run_id":"r","synthetic":true,"smoothing":{smoothing}}}"#
    )
}

fn frame(sequence: u32, timestamp: u32, shapes: &str) -> String {
    format!(
        r#"{{"kind":"frame","sequence":"{sequence}","timestamp_ms":"{timestamp}","blend_shapes":{shapes}}}"#
    )
}

fn reset(sequence: u32) -> String {
    format!(r#"{{"kind":"reset","sequence":"{sequence}"}}"#)
}

fn run(lines: &[String]) -> Result<String, String> {
    let text = lines.join("\n") + "\n";
    facelink_replay::run_replay(text.as_bytes(), SHA).map_err(|error| error.to_string())
}

#[test]
fn every_smoother_type_is_accepted() {
    let p = r#""min_cutoff_hz":1.0,"beta":0.0,"d_cutoff_hz":1.0,"prediction_ms":0.0"#;
    let categories = format!(
        r#"{{"type":"CATEGORY_AWARE","categories":{{"mouth":{{{p}}},"eye":{{{p}}},"brow":{{{p}}},"cheek":{{{p}}},"jaw":{{{p}}},"other":{{{p}}}}}}}"#
    );
    for smoothing in [
        r#"{"type":"EMA","alpha":0.5}"#.to_string(),
        format!(r#"{{"type":"ONE_EURO",{p}}}"#),
        categories,
        KALMAN.to_string(),
    ] {
        let output = run(&[
            header(&smoothing),
            frame(1, 0, r#"{"jawOpen":0.5}"#),
            reset(2),
            frame(3, 33, r#"{}"#),
        ])
        .unwrap_or_else(|error| panic!("{smoothing}: {error}"));
        assert!(output.contains("facelink-live-smoother-output/1"));
        assert_eq!(output.lines().count(), 4);
    }
}

#[test]
fn output_rows_follow_the_input_operations() {
    let output = run(&[
        header(r#"{"type":"EMA","alpha":0.5}"#),
        frame(1, 0, r#"{"jawOpen":0.5}"#),
        frame(2, 33, r#"{"jawOpen":0.0}"#),
        reset(3),
        frame(4, 66, r#"{"jawOpen":1.0}"#),
    ])
    .unwrap();
    let rows: Vec<&str> = output.lines().collect();
    assert!(rows[0].contains(r#""smoother_id":"kotlin-live-ema""#));
    assert!(rows[0].contains(r#""implementation":"rust""#));
    assert_eq!(
        rows[2],
        r#"{"kind":"frame","sequence":"2","timestamp_ms":"33","smoothed":{"jawOpen":0.25}}"#
    );
    assert_eq!(rows[3], r#"{"kind":"reset","sequence":"3"}"#);
    assert_eq!(
        rows[4],
        r#"{"kind":"frame","sequence":"4","timestamp_ms":"66","smoothed":{"jawOpen":1.0}}"#
    );
}

#[test]
fn structural_errors_are_rejected() {
    let good = frame(1, 0, r#"{"jawOpen":0.5}"#);
    let cases: Vec<Vec<String>> = vec![
        // No frame at all, only a reset.
        vec![header(KALMAN), reset(1)],
        // Sequence gap and a sequence that does not start at 1.
        vec![header(KALMAN), good.clone(), frame(3, 33, "{}")],
        vec![header(KALMAN), frame(2, 0, "{}")],
        // Unknown keys on the header, the smoothing object and a record.
        vec![
            header(&KALMAN.replace("\"type\"", "\"extra\":1,\"type\"")),
            good.clone(),
        ],
        vec![
            header(KALMAN),
            r#"{"kind":"reset","sequence":"1","timestamp_ms":"0"}"#.into(),
            good.clone(),
        ],
        // Unknown smoother type, record kind, and channel; out-of-range coefficient.
        vec![header(r#"{"type":"NEURO_PREDICTIVE"}"#), good.clone()],
        vec![
            header(KALMAN),
            r#"{"kind":"skip","sequence":"1"}"#.into(),
            good.clone(),
        ],
        vec![header(KALMAN), frame(1, 0, r#"{"jawClosed":0.5}"#)],
        vec![header(KALMAN), frame(1, 0, r#"{"jawOpen":1.5}"#)],
        // Out-of-contract parameter values.
        vec![header(r#"{"type":"EMA","alpha":1.01}"#), good.clone()],
        vec![
            header(&KALMAN.replace("\"process_noise\":0.001", "\"process_noise\":0")),
            good.clone(),
        ],
        vec![
            header(&KALMAN.replace("\"0\"}", "\"2147483648\"}")),
            good.clone(),
        ],
        vec![header(&KALMAN.replace("\"0\"}", "0}")), good.clone()],
    ];
    for lines in cases {
        assert!(run(&lines).is_err(), "accepted: {lines:?}");
    }
}

/// Positive in f64 but zero once narrowed to the f32 the Kotlin constructor sees.
#[test]
fn kotlin_constructor_checks_run_on_the_f32_value() {
    let error = run(&[
        header(&KALMAN.replace("\"process_noise\":0.001", "\"process_noise\":1e-50")),
        frame(1, 0, r#"{"jawOpen":0.5}"#),
    ])
    .unwrap_err();
    assert!(error.contains("processNoise must be positive"), "{error}");
}

#[test]
fn observation_replay_inputs_still_use_the_observation_reader() {
    let error = run(&[
        r#"{"kind":"header","schema_version":"facelink-observation-replay/1"}"#.into(),
        frame(1, 0, "{}"),
    ])
    .unwrap_err();
    assert!(error.contains("invalid replay input"), "{error}");
    assert!(!error.contains("smoothing"), "{error}");
}
