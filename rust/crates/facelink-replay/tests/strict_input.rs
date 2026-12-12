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
    assert!(!dir.join("out.jsonl.partial").exists());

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
