//! R01/R02/R05-R07: malformed input must fail before any output exists.

use std::process::Command;

const SHA: &str = "0123456789abcdef0123456789abcdef01234567";

fn temporal(extra_key: &str) -> String {
    let p = r#"{"min_cutoff_hz":1.0,"beta":0.0,"d_cutoff_hz":1.0,"prediction_ms":0.0}"#;
    format!(
        r#""temporal":{{"algorithm":"NONE","one_euro":{p},"categories":{{"mouth":{p},"eye":{p},"brow":{p},"cheek":{p},"jaw":{p},"other":{p}}},"reset_gap_ms":"250"{extra_key}}}"#
    )
}

fn header_with(temporal_json: &str, extra: &str) -> String {
    format!(
        r#"{{"kind":"header","schema_version":"facelink-observation-replay/1","fixture_id":"f","run_id":"r","synthetic":true,"input_kind":"COEFFICIENT_ONLY_SYNTHETIC","source_clock_id":"c","processing":{{"configuration_id":"c","mode":"BASELINE",{temporal_json},"selection_routes":{{}},"calibration":null}}{extra}}}"#
    )
}

fn header() -> String {
    header_with(&temporal(""), "")
}

fn frame(seq: u32, shapes: &str) -> String {
    format!(
        r#"{{"kind":"frame","observation_sequence":"{seq}","context":{{"source_session_id":"s","epoch_id":"1","source_processing_revision":"0","source_configuration_id":"c"}},"timestamp_ms":"{}","is_tracking":true,"blend_shapes":{shapes}}}"#,
        seq * 33
    )
}

fn accepts(text: &str) -> bool {
    facelink_replay::run_replay(text.as_bytes(), SHA).is_ok()
}

fn doc(lines: &[String]) -> String {
    lines.join("\n") + "\n"
}

#[test]
fn well_formed_baseline_is_accepted() {
    assert!(accepts(&doc(&[header(), frame(1, r#"{"jawOpen":0.5}"#)])));
}

#[test]
fn duplicate_keys_are_rejected_everywhere() {
    let good = frame(1, r#"{"jawOpen":0.5}"#);
    assert!(
        !accepts(&doc(&[
            header(),
            frame(1, r#"{"jawOpen":0.5,"jawOpen":0.6}"#)
        ])),
        "channel map"
    );
    assert!(
        !accepts(&doc(&[
            header(),
            good.replace(r#""kind":"frame","#, r#""kind":"frame","kind":"frame","#)
        ])),
        "frame"
    );
    assert!(
        !accepts(&doc(&[
            header().replace(r#""run_id":"r","#, r#""run_id":"r","run_id":"r","#),
            good.clone()
        ])),
        "header"
    );
    assert!(
        !accepts(&doc(&[
            header_with(&temporal(r#","reset_gap_ms":"250""#), ""),
            good
        ])),
        "nested"
    );
}

#[test]
fn unknown_or_missing_keys_are_rejected() {
    let good = frame(1, "{}");
    assert!(!accepts(&doc(&[
        header_with(&temporal(""), r#","extra":1"#),
        good.clone()
    ])));
    assert!(!accepts(&doc(&[
        header().replace(r#""run_id":"r","#, ""),
        good.clone()
    ])));
    assert!(!accepts(&doc(&[
        header(),
        good.replace(r#""is_tracking":true,"#, "")
    ])));
}

#[test]
fn bad_values_are_rejected() {
    for shapes in [
        r#"{"notAChannel":0.1}"#,
        r#"{"jawOpen":1.5}"#,
        r#"{"jawOpen":-0.1}"#,
        r#"{"jawOpen":NaN}"#,
        r#"{"jawOpen":true}"#,
        r#"{"jawOpen":"0.5"}"#,
        r#"{"jawOpen":1e999}"#,
    ] {
        assert!(!accepts(&doc(&[header(), frame(1, shapes)])), "{shapes}");
    }
}

#[test]
fn sequence_must_count_from_one() {
    assert!(!accepts(&doc(&[header(), frame(2, "{}")])));
    assert!(!accepts(&doc(&[header(), frame(1, "{}"), frame(3, "{}")])));
}

#[test]
fn structural_problems_are_rejected() {
    assert!(!accepts(""));
    assert!(!accepts("   \n"));
    assert!(!accepts(&doc(&[header()])), "no frames");
    assert!(
        !accepts(&format!("{}\n\n{}\n", header(), frame(1, "{}"))),
        "blank line"
    );
    assert!(
        !accepts(&format!(
            "{}\n{}\n",
            header(),
            frame(1, "{}").replace("\"1\"", "\"01\"")
        )),
        "non canonical decimal"
    );
    assert!(!accepts(&doc(&[
        header().replace("\"synthetic\":true", "\"synthetic\":false"),
        frame(1, "{}")
    ])));
    assert!(!accepts(&doc(&[
        header().replace("\"reset_gap_ms\":\"250\"", "\"reset_gap_ms\":\"0\""),
        frame(1, "{}")
    ])));
    assert!(!accepts(&doc(&[
        header().replace("\"min_cutoff_hz\":1.0", "\"min_cutoff_hz\":0.0"),
        frame(1, "{}")
    ])));
}

#[test]
fn invalid_utf8_is_rejected() {
    let mut bytes = doc(&[header(), frame(1, "{}")]).into_bytes();
    bytes.insert(10, 0xff);
    assert!(facelink_replay::run_replay(&bytes, SHA).is_err());
}

#[test]
fn bad_input_exits_nonzero_and_writes_nothing() {
    let dir = std::env::temp_dir().join(format!("facelink-replay-strict-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let (input, output) = (dir.join("in.jsonl"), dir.join("out.jsonl"));
    std::fs::write(
        &input,
        doc(&[header(), frame(1, r#"{"jawOpen":0.5,"jawOpen":0.5}"#)]),
    )
    .unwrap();
    let status = Command::new(env!("CARGO_BIN_EXE_facelink-replay"))
        .arg(&input)
        .arg(&output)
        .arg(SHA)
        .status()
        .unwrap();
    assert_eq!(status.code(), Some(1));
    assert!(!output.exists());
    assert_eq!(
        std::fs::read_dir(&dir).unwrap().count(),
        1,
        "only the input remains"
    );

    std::fs::write(&input, doc(&[header(), frame(1, r#"{"jawOpen":0.5}"#)])).unwrap();
    let status = Command::new(env!("CARGO_BIN_EXE_facelink-replay"))
        .arg(&input)
        .arg(&output)
        .arg(SHA)
        .status()
        .unwrap();
    assert_eq!(status.code(), Some(0));
    assert_eq!(std::fs::read_to_string(&output).unwrap().lines().count(), 2);

    let status = Command::new(env!("CARGO_BIN_EXE_facelink-replay"))
        .arg(&input)
        .arg(&output)
        .status()
        .unwrap();
    assert_eq!(status.code(), Some(2));
    std::fs::remove_dir_all(dir).unwrap();
}

fn run_cli(args: &[&std::path::Path], flags: &[&str]) -> Option<i32> {
    Command::new(env!("CARGO_BIN_EXE_facelink-replay"))
        .args(flags)
        .args(args)
        .arg(SHA)
        .status()
        .unwrap()
        .code()
}

fn scratch(name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("facelink-replay-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn output_equal_to_input_is_refused_even_with_overwrite() {
    let dir = scratch("same");
    let input = dir.join("in.jsonl");
    let original = doc(&[header(), frame(1, "{}")]);
    std::fs::write(&input, &original).unwrap();
    assert_eq!(run_cli(&[&input, &input], &[]), Some(1));
    assert_eq!(run_cli(&[&input, &input], &["--overwrite"]), Some(1));
    // Same file reached through a differently spelled path.
    let alias = dir.join(".").join("in.jsonl");
    assert_eq!(run_cli(&[&input, &alias], &["--overwrite"]), Some(1));
    #[cfg(unix)]
    {
        let link = dir.join("link.jsonl");
        std::os::unix::fs::symlink(&input, &link).unwrap();
        assert_eq!(run_cli(&[&input, &link], &["--overwrite"]), Some(1));
        let hard = dir.join("hard.jsonl");
        std::fs::hard_link(&input, &hard).unwrap();
        assert_eq!(run_cli(&[&input, &hard], &["--overwrite"]), Some(1));
    }
    assert_eq!(std::fs::read_to_string(&input).unwrap(), original);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn existing_output_needs_the_overwrite_flag() {
    let dir = scratch("overwrite");
    let (input, output) = (dir.join("in.jsonl"), dir.join("out.jsonl"));
    std::fs::write(&input, doc(&[header(), frame(1, "{}")])).unwrap();
    std::fs::write(&output, "KEEP").unwrap();
    assert_eq!(run_cli(&[&input, &output], &[]), Some(1));
    assert_eq!(std::fs::read_to_string(&output).unwrap(), "KEEP");
    assert_eq!(run_cli(&[&input, &output], &["--overwrite"]), Some(0));
    assert!(std::fs::read_to_string(&output)
        .unwrap()
        .starts_with("{\"kind\":\"header\""));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn failed_overwrite_keeps_the_existing_output() {
    let dir = scratch("failed");
    let (input, output) = (dir.join("in.jsonl"), dir.join("out.jsonl"));
    std::fs::write(&input, doc(&[header(), frame(2, "{}")])).unwrap();
    std::fs::write(&output, "KEEP").unwrap();
    assert_eq!(run_cli(&[&input, &output], &["--overwrite"]), Some(1));
    assert_eq!(std::fs::read_to_string(&output).unwrap(), "KEEP");
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn staging_never_touches_unrelated_files() {
    let dir = scratch("staging");
    let (input, output) = (dir.join("in.jsonl"), dir.join("out.jsonl"));
    std::fs::write(&input, doc(&[header(), frame(1, "{}")])).unwrap();
    let unrelated = [
        dir.join("out.jsonl.partial"),
        dir.join(".out.jsonl.partial"),
    ];
    for path in &unrelated {
        std::fs::write(path, "UNRELATED").unwrap();
    }
    assert_eq!(run_cli(&[&input, &output], &[]), Some(0));
    for path in &unrelated {
        assert_eq!(std::fs::read_to_string(path).unwrap(), "UNRELATED");
    }
    let leftovers = std::fs::read_dir(&dir).unwrap().count();
    assert_eq!(
        leftovers, 4,
        "input, output and the two unrelated files only"
    );
    std::fs::remove_dir_all(dir).unwrap();
}

fn landmark_header(estimator: &str) -> String {
    header().replace(
        r#""input_kind":"COEFFICIENT_ONLY_SYNTHETIC","#,
        &format!(r#""input_kind":"LANDMARK_SYNTHETIC","estimator":{estimator},"#),
    )
}

fn landmark_frame(seq: u32, extra: &str) -> String {
    let landmarks =
        r#","landmarks":[[0.5,0.5]],"source_image_width":"640","source_image_height":"480""#;
    let base = frame(seq, "{}");
    format!("{}{landmarks}{extra}}}", &base[..base.len() - 1])
}

const ESTIMATOR: &str = r#"{"family":"MEDIAPIPE","model_sha256":null,"mirrored_before_inference":null,"input_width":"640","input_height":"480"}"#;

#[test]
fn landmark_kind_requires_exactly_its_own_keys() {
    assert!(accepts(&doc(&[
        landmark_header(ESTIMATOR),
        landmark_frame(1, "")
    ])));
    // Coefficient frames in a landmark replay, and landmark frames in a coefficient replay, are refused.
    assert!(!accepts(&doc(&[
        landmark_header(ESTIMATOR),
        frame(1, "{}")
    ])));
    assert!(!accepts(&doc(&[header(), landmark_frame(1, "")])));
    assert!(!accepts(&doc(&[
        header_with(&temporal(""), &format!(r#","estimator":{ESTIMATOR}"#)),
        frame(1, "{}"),
    ])));
    for bad in [
        ESTIMATOR.replace("MEDIAPIPE", "ARKIT"),
        ESTIMATOR.replace(r#""model_sha256":null"#, r#""model_sha256":"ABC""#),
        ESTIMATOR.replace(r#""input_width":"640""#, r#""input_width":"0""#),
        ESTIMATOR.replace(r#""input_height":"480""#, r#""input_height":"2147483648""#),
        ESTIMATOR.replace(
            r#""mirrored_before_inference":null"#,
            r#""mirrored_before_inference":"no""#,
        ),
    ] {
        assert!(
            !accepts(&doc(&[landmark_header(&bad), landmark_frame(1, "")])),
            "{bad}"
        );
    }
    let unknown = landmark_frame(1, r#","depth":1"#);
    assert!(!accepts(&doc(&[landmark_header(ESTIMATOR), unknown])));
    let far = landmark_frame(1, "").replace("[[0.5,0.5]]", "[[1000.5,0.5]]");
    assert!(!accepts(&doc(&[landmark_header(ESTIMATOR), far])));
    let triple = landmark_frame(1, "").replace("[[0.5,0.5]]", "[[0.5,0.5,0.1]]");
    assert!(!accepts(&doc(&[landmark_header(ESTIMATOR), triple])));
}
