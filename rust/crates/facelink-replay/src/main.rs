//! `facelink-replay [--overwrite] <input.jsonl> <output.jsonl> <source-sha>`
//!
//! Exit status: 0 success, 1 rejected input, configuration or output path (nothing is written),
//! 2 usage error.

use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

const SHA_LENGTH: usize = 40;
const TEMP_ATTEMPTS: u32 = 100;
const USAGE: &str =
    "usage: facelink-replay [--overwrite] <input.jsonl> <output.jsonl> <40-hex-source-sha>";

fn main() -> ExitCode {
    let mut overwrite = false;
    let mut positional: Vec<String> = Vec::new();
    for arg in std::env::args().skip(1) {
        if arg == "--overwrite" {
            overwrite = true;
        } else {
            positional.push(arg);
        }
    }
    let [input, output, sha] = positional.as_slice() else {
        eprintln!("{USAGE}");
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
    match run(Path::new(input), Path::new(output), sha, overwrite) {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("facelink-replay: {message}");
            ExitCode::from(1)
        }
    }
}

fn run(input: &Path, output: &Path, sha: &str, overwrite: bool) -> Result<(), String> {
    let bytes =
        fs::read(input).map_err(|error| format!("cannot read {}: {error}", input.display()))?;
    check_output_target(input, output, overwrite)?;
    let rendered = facelink_replay::run_replay(&bytes, sha).map_err(|error| error.to_string())?;
    publish(output, rendered.as_bytes(), overwrite)
}

/// Refuses to clobber the input or, without `--overwrite`, any existing output.
fn check_output_target(input: &Path, output: &Path, overwrite: bool) -> Result<(), String> {
    if same_file(input, output) {
        return Err(format!(
            "output {} is the same file as the input",
            output.display()
        ));
    }
    if !overwrite && fs::symlink_metadata(output).is_ok() {
        return Err(format!(
            "output {} already exists; pass --overwrite to replace it",
            output.display()
        ));
    }
    Ok(())
}

fn same_file(input: &Path, output: &Path) -> bool {
    let Ok(resolved_input) = input.canonicalize() else {
        return false;
    };
    if output
        .canonicalize()
        .is_ok_and(|resolved| resolved == resolved_input)
    {
        return true;
    }
    // A dangling output path still resolves through its parent directory.
    let (parent, name) = (output.parent().unwrap_or(Path::new("")), output.file_name());
    let parent = if parent.as_os_str().is_empty() {
        Path::new(".")
    } else {
        parent
    };
    parent
        .canonicalize()
        .ok()
        .zip(name)
        .is_some_and(|(directory, name)| directory.join(name) == resolved_input)
        || hard_linked(input, output)
}

#[cfg(unix)]
fn hard_linked(input: &Path, output: &Path) -> bool {
    use std::os::unix::fs::MetadataExt;
    match (fs::metadata(input), fs::metadata(output)) {
        (Ok(a), Ok(b)) => a.dev() == b.dev() && a.ino() == b.ino(),
        _ => false,
    }
}

#[cfg(not(unix))]
fn hard_linked(_input: &Path, _output: &Path) -> bool {
    false
}

/// Writes to an exclusively created sibling file, then moves it into place.
/// Only the file this call created is ever removed.
fn publish(output: &Path, contents: &[u8], overwrite: bool) -> Result<(), String> {
    let (staging, mut file) = create_staging_file(output)?;
    let written = file.write_all(contents).and_then(|()| file.sync_all());
    drop(file);
    let result = written
        .map_err(|error| format!("cannot write {}: {error}", staging.display()))
        .and_then(|()| {
            if overwrite {
                fs::rename(&staging, output)
            } else {
                // Hard-linking fails if the target appeared meanwhile, so a concurrent writer is never replaced.
                fs::hard_link(&staging, output).and_then(|()| fs::remove_file(&staging))
            }
            .map_err(|error| format!("cannot move output into place: {error}"))
        });
    if result.is_err() {
        let _ = fs::remove_file(&staging);
    }
    result
}

fn create_staging_file(output: &Path) -> Result<(PathBuf, fs::File), String> {
    let directory = match output.parent() {
        Some(parent) if !parent.as_os_str().is_empty() => parent,
        _ => Path::new("."),
    };
    let name = output
        .file_name()
        .ok_or_else(|| format!("output {} has no file name", output.display()))?;
    for attempt in 0..TEMP_ATTEMPTS {
        let mut staging_name = std::ffi::OsString::from(".");
        staging_name.push(name);
        staging_name.push(format!(".{}.{attempt}.partial", std::process::id()));
        let staging = directory.join(staging_name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&staging)
        {
            Ok(file) => return Ok((staging, file)),
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(format!("cannot create {}: {error}", staging.display())),
        }
    }
    Err(format!(
        "no free temporary name next to {}",
        output.display()
    ))
}
