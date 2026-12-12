//! Writer for `facelink-observation-output/1`.

use facelink_core::{Alternative, FrameOutcome, ObservedChannels, SelectionProvenance};
use std::collections::BTreeMap;
use std::fmt::Write as _;

use crate::json::write_string;

pub const OUTPUT_SCHEMA: &str = "facelink-observation-output/1";
pub const SUPPORTED_SUBSET: &str = "COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1";
pub const LANDMARK_SUPPORTED_SUBSET: &str = "LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1";
const SEMANTIC_INTENT: &str = "CANONICAL_ALTERNATIVE_CANDIDATE";

pub struct OutputHeader<'a> {
    pub fixture_id: &'a str,
    pub run_id: &'a str,
    pub source_sha: &'a str,
    pub input_sha256: &'a str,
    pub supported_subset: &'a str,
}

pub fn render(header: &OutputHeader<'_>, outcomes: &[FrameOutcome]) -> String {
    let mut out = String::new();
    out.push_str("{\"kind\":\"header\",\"schema_version\":");
    string(&mut out, OUTPUT_SCHEMA);
    field(&mut out, "fixture_id", header.fixture_id);
    field(&mut out, "run_id", header.run_id);
    field(&mut out, "implementation", "rust");
    field(&mut out, "implementation_source_sha", header.source_sha);
    field(&mut out, "input_sha256", header.input_sha256);
    field(&mut out, "supported_subset", header.supported_subset);
    out.push_str("}\n");
    for outcome in outcomes {
        frame(&mut out, outcome);
        out.push('\n');
    }
    out
}

pub(crate) fn string(out: &mut String, text: &str) {
    write_string(out, text);
}

pub(crate) fn field(out: &mut String, key: &str, text: &str) {
    out.push(',');
    string(out, key);
    out.push(':');
    string(out, text);
}

fn number(out: &mut String, value: f32) {
    // Debug formatting is the shortest round-trip form and always a valid JSON number for finite values.
    let _ = write!(out, "{value:?}");
}

fn optional_string(out: &mut String, text: Option<&str>) {
    match text {
        Some(text) => string(out, text),
        None => out.push_str("null"),
    }
}

pub(crate) fn shapes(out: &mut String, channels: &ObservedChannels) {
    let mut sorted: Vec<_> = channels
        .iter()
        .map(|(channel, value)| (channel.name(), *value))
        .collect();
    sorted.sort_by_key(|(name, _)| *name);
    out.push('{');
    for (index, (name, value)) in sorted.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }
        string(out, name);
        out.push(':');
        number(out, *value);
    }
    out.push('}');
}

fn optional_shapes(out: &mut String, channels: Option<&ObservedChannels>) {
    match channels {
        Some(channels) => shapes(out, channels),
        None => out.push_str("null"),
    }
}

fn frame(out: &mut String, outcome: &FrameOutcome) {
    let context = &outcome.input_context;
    out.push_str("{\"kind\":\"frame\",\"observation_sequence\":");
    string(out, &outcome.observation_sequence.to_string());
    out.push_str(",\"input_context\":{\"source_session_id\":");
    string(out, &context.session_id);
    out.push_str(",\"epoch_id\":");
    string(out, &context.epoch_id.to_string());
    out.push_str(",\"source_processing_revision\":");
    string(out, &context.processing_revision.to_string());
    out.push_str(",\"source_configuration_id\":");
    string(out, &context.source_configuration_id);
    out.push_str("},\"timestamp_ms\":");
    string(out, &outcome.timestamp_ms.to_string());
    out.push_str(",\"status\":");
    string(out, outcome.status.name());
    out.push_str(",\"rejection\":");
    optional_string(out, outcome.rejection.map(|rejection| rejection.name()));
    out.push_str(",\"estimator\":");
    shapes(out, &outcome.estimator);
    out.push_str(",\"alternatives\":");
    alternatives(out, outcome.alternatives.as_deref());
    out.push_str(",\"selected\":");
    optional_shapes(out, outcome.selected.as_ref());
    out.push_str(",\"selection_provenance\":");
    provenance(out, outcome.selection_provenance.as_ref());
    out.push_str(",\"trial\":");
    optional_shapes(out, outcome.trial.as_ref());
    out.push_str(",\"published\":");
    optional_shapes(out, outcome.published.as_ref());
    out.push_str(",\"processing\":");
    processing(out, outcome);
    out.push('}');
}

fn alternatives(out: &mut String, items: Option<&[Alternative]>) {
    let Some(items) = items else {
        out.push_str("null");
        return;
    };
    let mut sorted: Vec<&Alternative> = items.iter().collect();
    sorted.sort_by(|left, right| left.producer_id.cmp(&right.producer_id));
    out.push('[');
    for (index, item) in sorted.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }
        out.push_str("{\"producer_id\":");
        string(out, &item.producer_id);
        out.push_str(",\"implementation_revision\":");
        string(out, item.implementation_revision);
        out.push_str(",\"semantic_id\":");
        string(out, &item.semantic_id);
        out.push_str(",\"semantic_intent\":");
        string(out, SEMANTIC_INTENT);
        out.push_str(",\"proposed_target\":");
        string(out, item.proposed_target.name());
        out.push_str(",\"value\":");
        match item.value {
            Some(value) => number(out, value),
            None => out.push_str("null"),
        }
        out.push_str(",\"readiness\":");
        string(out, item.readiness.name());
        out.push_str(",\"reason\":");
        optional_string(out, item.reason);
        out.push('}');
    }
    out.push(']');
}

fn provenance(
    out: &mut String,
    items: Option<&BTreeMap<facelink_core::Channel, SelectionProvenance>>,
) {
    let Some(items) = items else {
        out.push_str("null");
        return;
    };
    let mut sorted: Vec<_> = items
        .iter()
        .map(|(channel, entry)| (channel.name(), entry))
        .collect();
    sorted.sort_by_key(|(name, _)| *name);
    out.push('[');
    for (index, (name, entry)) in sorted.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }
        out.push_str("{\"target\":");
        string(out, name);
        out.push_str(",\"source\":");
        string(out, entry.source.name());
        out.push_str(",\"producer_id\":");
        optional_string(out, entry.producer_id.as_deref());
        out.push_str(",\"mode\":");
        optional_string(out, entry.mode.map(|mode| mode.name()));
        out.push_str(",\"reason\":");
        optional_string(out, entry.reason);
        out.push('}');
    }
    out.push(']');
}

fn processing(out: &mut String, outcome: &FrameOutcome) {
    let receipt = &outcome.receipt;
    out.push_str("{\"configuration_id\":");
    string(out, &receipt.configuration_id);
    out.push_str(",\"mode\":");
    string(out, receipt.mode.name());
    out.push_str(",\"temporal_algorithm_id\":");
    string(out, receipt.temporal_algorithm_id);
    out.push_str(",\"profile_tag\":");
    optional_string(out, receipt.profile_tag.as_deref());
    out.push_str(",\"source_processing_revision\":");
    optional_string(
        out,
        receipt
            .source_processing_revision
            .map(|revision| revision.to_string())
            .as_deref(),
    );
    out.push_str(",\"dynamics_reset\":");
    out.push_str(if receipt.dynamics_reset {
        "true"
    } else {
        "false"
    });
    out.push_str(",\"processing_duration_ns\":null,\"timing_status\":\"NOT_MEASURED\"}");
}
