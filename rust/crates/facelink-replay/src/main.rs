//! `facelink-replay <input.jsonl> <output.jsonl> <source-sha>`
//!
//! Exit status: 0 success, 1 rejected input or configuration (nothing written), 2 usage error.

use std::path::{Path, PathBuf};
use std::process::ExitCode;

const SHA_LENGTH: usize = 40;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [input, output, sha] = args.as_slice() else {
        eprintln!("usage: facelink-replay <input.jsonl> <output.jsonl> <40-hex-source-sha>");
        return ExitCode::from(2);
    };
    if sha.len() != SHA_LENGTH
        || !sha
            .bytes()
            .all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
    {
        eprintln!("source sha must be 40 lowercase hex characters");
        return ExitCode::from(2);
    }
    match run(Path::new(input), Path::new(output), sha) {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("facelink-replay: {message}");
            ExitCode::from(1)
        }
    }
}

fn run(input: &Path, output: &Path, sha: &str) -> Result<(), String> {
    let bytes = std::fs::read(input)
        .map_err(|error| format!("cannot read {}: {error}", input.display()))?;
    let rendered = facelink_replay::run_replay(&bytes, sha).map_err(|error| error.to_string())?;
    // Write beside the target and rename so a reader never sees a partial file.
    let mut staging: PathBuf = output.to_path_buf();
    staging.as_mut_os_string().push(".partial");
    std::fs::write(&staging, rendered)
        .map_err(|error| format!("cannot write {}: {error}", staging.display()))?;
    std::fs::rename(&staging, output).map_err(|error| {
        let _ = std::fs::remove_file(&staging);
        format!("cannot move output into place: {error}")
    })
}
