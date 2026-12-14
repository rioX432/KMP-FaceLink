/*
 * Copyright (c) KMP-FaceLink contributors. Licensed under Apache-2.0.
 *
 * Foreign-language consumer of the facelink-native C ABI. Built by run_c_consumer.sh with the
 * system C compiler against the built static and dynamic libraries (not against Rust sources),
 * then executed. Exercises create / submit / read / reset / release and the failure paths, and
 * times submit and read from C. Exit code 0 only when every check passed.
 */

#define _POSIX_C_SOURCE 199309L /* clock_gettime */

#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "facelink_native.h"

_Static_assert(sizeof(FlnObservation) == 216 || sizeof(void*) != 8, "FlnObservation layout");
_Static_assert(sizeof(FlnSnapshot) == 856, "FlnSnapshot layout");
_Static_assert(sizeof(FlnSessionConfig) == 152 || sizeof(void*) != 8, "FlnSessionConfig layout");
_Static_assert(sizeof(FlnSubmitResult) == 32, "FlnSubmitResult layout");
_Static_assert(sizeof(FlnCapabilities) == 48, "FlnCapabilities layout");

static int failures = 0;

#define CHECK(condition)                                                              \
    do {                                                                              \
        if (!(condition)) {                                                           \
            char message_[256] = {0};                                                 \
            fln_last_error(message_, sizeof message_, NULL);                          \
            fprintf(stderr, "FAIL %s:%d: %s (last error: %s)\n", __FILE__, __LINE__, \
                    #condition, message_);                                            \
            failures++;                                                               \
        }                                                                             \
    } while (0)

enum { JAW_OPEN = 17, EYE_BLINK_LEFT = 0, EYE_BLINK_RIGHT = 7, TONGUE_OUT = 51 };
enum { BENCH_FRAMES = 200000, FRAME_MS = 33 };

static const char SOURCE_SESSION[] = "c-host-camera";
static const char SOURCE_CONFIG[] = "c-host-estimator";
static const char CONFIG_ID[] = "c-consumer";

static FlnUtf8 span(const char* text) {
    FlnUtf8 result = {(const uint8_t*)text, strlen(text)};
    return result;
}

static FlnSessionConfig make_config(uint32_t mode, uint32_t temporal) {
    FlnSessionConfig config;
    memset(&config, 0, sizeof config);
    config.struct_size = sizeof config;
    config.abi_version = FLN_ABI_VERSION;
    config.configuration_id = span(CONFIG_ID);
    config.mode = mode;
    config.temporal_algorithm = temporal;
    FlnOneEuroParams params = {1.0f, 0.05f, 1.0f, 0.0f};
    config.one_euro = params;
    for (int i = 0; i < FLN_CATEGORY_COUNT; i++) config.categories[i] = params;
    config.reset_gap_ms = 250;
    return config;
}

static FlnObservation make_observation(uint64_t sequence, int64_t timestamp_ms, const float* values,
                                       uint64_t mask) {
    FlnObservation observation;
    memset(&observation, 0, sizeof observation);
    observation.struct_size = sizeof observation;
    observation.schema_version = FLN_OBSERVATION_SCHEMA_V1;
    observation.observation_sequence = sequence;
    observation.timestamp_ms = timestamp_ms;
    observation.timestamp_domain = FLN_CLOCK_HOST_MONOTONIC_MS;
    observation.source_session_id = span(SOURCE_SESSION);
    observation.source_configuration_id = span(SOURCE_CONFIG);
    observation.epoch_id = 1;
    observation.is_tracking = 1;
    observation.present_mask = mask;
    observation.blend_shapes = values;
    observation.blend_shapes_len = FLN_CHANNEL_COUNT;
    return observation;
}

static void check_metadata(void) {
    CHECK(fln_abi_version() == FLN_ABI_VERSION);
    FlnCapabilities capabilities;
    memset(&capabilities, 0, sizeof capabilities);
    capabilities.struct_size = sizeof capabilities;
    CHECK(fln_get_capabilities(&capabilities) == FLN_STATUS_OK);
    CHECK(capabilities.channel_count == FLN_CHANNEL_COUNT);
    CHECK((capabilities.unsupported_features & FLN_FEATURE_LANDMARKS) != 0);
    CHECK((capabilities.supported_features & FLN_FEATURE_HEAD_MATRIX) != 0);

    char name[32];
    uintptr_t length = 0;
    CHECK(fln_channel_name(EYE_BLINK_LEFT, name, sizeof name, &length) == FLN_STATUS_OK);
    CHECK(strcmp(name, "eyeBlinkLeft") == 0 && length == strlen("eyeBlinkLeft"));
    CHECK(fln_channel_name(EYE_BLINK_RIGHT, name, sizeof name, &length) == FLN_STATUS_OK);
    CHECK(strcmp(name, "eyeBlinkRight") == 0);
    CHECK(fln_channel_name(JAW_OPEN, name, sizeof name, &length) == FLN_STATUS_OK);
    CHECK(strcmp(name, "jawOpen") == 0);
    CHECK(fln_channel_name(TONGUE_OUT, name, sizeof name, &length) == FLN_STATUS_OK);
    CHECK(strcmp(name, "tongueOut") == 0);
    CHECK(fln_channel_name(FLN_CHANNEL_COUNT, name, sizeof name, &length) == FLN_STATUS_OUT_OF_RANGE);
    CHECK(fln_channel_name(0, name, 4, &length) == FLN_STATUS_BUFFER_TOO_SMALL);
}

static void check_create_failures(void) {
    uint64_t handle = 99;
    FlnSessionConfig config = make_config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    config.abi_version = FLN_ABI_VERSION + 1;
    CHECK(fln_session_create(&config, &handle) == FLN_STATUS_ABI_VERSION_MISMATCH && handle == 0);
    char message[256];
    CHECK(fln_last_error(message, sizeof message, NULL) == FLN_STATUS_OK);
    CHECK(strstr(message, "ABI version") != NULL);
    config = make_config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    config.struct_size -= 8;
    CHECK(fln_session_create(&config, &handle) == FLN_STATUS_STRUCT_SIZE_MISMATCH);
    config = make_config(0, FLN_TEMPORAL_NONE);
    CHECK(fln_session_create(&config, &handle) == FLN_STATUS_INVALID_CONFIG);
    CHECK(fln_session_create(NULL, &handle) == FLN_STATUS_NULL_ARGUMENT);
}

static void check_session(void) {
    uint64_t handle = 0;
    FlnSessionConfig config = make_config(FLN_MODE_SELECTED, FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1);
    CHECK(fln_session_create(&config, &handle) == FLN_STATUS_OK && handle != 0);

    FlnSnapshot snapshot;
    memset(&snapshot, 0, sizeof snapshot);
    snapshot.struct_size = sizeof snapshot;
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_NO_SNAPSHOT);

    /* Partial frame: jawOpen measured 0.75, eyeBlinkLeft measured at rest (0), tongueOut absent. */
    float values[FLN_CHANNEL_COUNT] = {0};
    values[JAW_OPEN] = 0.75f;
    values[TONGUE_OUT] = 123.0f; /* garbage in an absent slot must never be read */
    uint64_t mask = (1ull << JAW_OPEN) | (1ull << EYE_BLINK_LEFT);
    FlnObservation observation = make_observation(1, 1000, values, mask);
    observation.flags = FLN_OBS_HAS_HEAD_POSE | FLN_OBS_HAS_HEAD_MATRIX | FLN_OBS_HAS_RESULT_TIMESTAMP;
    observation.result_timestamp_ms = 1012;
    observation.head_space = FLN_HEAD_SPACE_LEGACY_EULER_DEG_M;
    float pose[FLN_HEAD_POSE_LEN] = {-5.0f, 10.0f, 2.5f, 0.05f, -0.1f, 0.2f};
    memcpy(observation.head_pose, pose, sizeof pose);
    for (int i = 0; i < FLN_HEAD_MATRIX_LEN; i++) observation.head_matrix[i] = (float)i + 0.5f;
    observation.matrix_layout = FLN_MATRIX_COLUMN_MAJOR;

    FlnSubmitResult result;
    memset(&result, 0, sizeof result);
    result.struct_size = sizeof result;
    CHECK(fln_session_submit(handle, &observation, &result) == FLN_STATUS_OK);
    CHECK(result.frame_status == FLN_FRAME_ACCEPTED && result.published == 1);
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_OK);
    CHECK(snapshot.schema_version == FLN_SNAPSHOT_SCHEMA_V1 && snapshot.session_generation == 1);
    CHECK(snapshot.observation_sequence == 1 && snapshot.timestamp_ms == 1000);
    CHECK(snapshot.result_timestamp_ms - snapshot.timestamp_ms == 12);
    CHECK(snapshot.raw_present_mask == mask && snapshot.published_present_mask == mask);
    CHECK(snapshot.raw[JAW_OPEN] == 0.75f && snapshot.raw[EYE_BLINK_LEFT] == 0.0f);
    CHECK(snapshot.raw[TONGUE_OUT] == 0.0f && (snapshot.raw_present_mask & (1ull << TONGUE_OUT)) == 0);
    CHECK(snapshot.published_plane == FLN_PLANE_PROCESSED);
    CHECK(snapshot.processed_applied == FLN_APPLIED_TEMPORAL);
    CHECK(memcmp(snapshot.head_pose, pose, sizeof pose) == 0); /* degrees and metres, unconverted */
    CHECK(snapshot.head_matrix[12] == 12.5f && snapshot.matrix_layout == FLN_MATRIX_COLUMN_MAJOR);

    /* Core rejections keep the snapshot. */
    observation.observation_sequence = 2;
    CHECK(fln_session_submit(handle, &observation, &result) == FLN_STATUS_OK);
    CHECK(result.frame_status == FLN_FRAME_REJECTED && result.rejection == FLN_REJECTION_DUPLICATE_INPUT);
    observation.timestamp_ms = 900;
    observation.result_timestamp_ms = 900;
    CHECK(fln_session_submit(handle, &observation, &result) == FLN_STATUS_OK);
    CHECK(result.rejection == FLN_REJECTION_OUT_OF_ORDER_INPUT && result.published == 0);
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_OK && snapshot.observation_sequence == 1);

    /* Contract violations never reach the core. */
    FlnObservation bad = make_observation(3, 1033, values, mask);
    bad.blend_shapes_len = 51;
    CHECK(fln_session_submit(handle, &bad, &result) == FLN_STATUS_BUFFER_LENGTH);
    bad = make_observation(3, 1033, values, mask);
    bad.schema_version = 2;
    CHECK(fln_session_submit(handle, &bad, &result) == FLN_STATUS_UNKNOWN_SCHEMA);
    bad = make_observation(3, 1033, values, mask);
    bad.struct_size = 8;
    CHECK(fln_session_submit(handle, &bad, &result) == FLN_STATUS_STRUCT_SIZE_MISMATCH);
    bad = make_observation(3, 1033, values, mask | (1ull << 60));
    CHECK(fln_session_submit(handle, &bad, &result) == FLN_STATUS_INVALID_OBSERVATION);
    CHECK(fln_session_submit(handle, NULL, &result) == FLN_STATUS_NULL_ARGUMENT);

    /* Reset: new generation, no old snapshot, earlier timestamps accepted again. */
    CHECK(fln_session_reset(handle) == FLN_STATUS_OK);
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_NO_SNAPSHOT);
    FlnObservation restarted = make_observation(1, 10, values, mask);
    CHECK(fln_session_submit(handle, &restarted, &result) == FLN_STATUS_OK);
    CHECK(result.frame_status == FLN_FRAME_ACCEPTED && result.session_generation == 2);
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_OK && snapshot.session_generation == 2);
    CHECK((snapshot.flags & FLN_SNAP_HAS_HEAD_POSE) == 0);

    /* Release: the handle is stale forever. */
    CHECK(fln_session_release(handle) == FLN_STATUS_OK);
    CHECK(fln_session_submit(handle, &restarted, &result) == FLN_STATUS_STALE_HANDLE);
    CHECK(fln_session_read_latest(handle, &snapshot) == FLN_STATUS_STALE_HANDLE);
    CHECK(fln_session_release(handle) == FLN_STATUS_STALE_HANDLE);
    CHECK(fln_session_reset(0) == FLN_STATUS_STALE_HANDLE);
}

static double now_ns(void) {
    struct timespec time;
    clock_gettime(CLOCK_MONOTONIC, &time);
    return (double)time.tv_sec * 1e9 + (double)time.tv_nsec;
}

static void bench(void) {
    uint64_t handle = 0;
    FlnSessionConfig config = make_config(FLN_MODE_SELECTED, FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1);
    CHECK(fln_session_create(&config, &handle) == FLN_STATUS_OK);
    float values[FLN_CHANNEL_COUNT] = {0};
    uint64_t mask = (1ull << 51) - 1; /* 51 measured channels, no tongueOut */
    FlnSubmitResult result;
    memset(&result, 0, sizeof result);
    result.struct_size = sizeof result;
    FlnSnapshot snapshot;
    memset(&snapshot, 0, sizeof snapshot);
    snapshot.struct_size = sizeof snapshot;
    double started = now_ns();
    for (uint64_t sequence = 1; sequence <= BENCH_FRAMES; sequence++) {
        for (int i = 0; i < 51; i++) values[i] = (float)((sequence + (uint64_t)i) % 97) / 97.0f;
        FlnObservation observation = make_observation(sequence, (int64_t)sequence * FRAME_MS, values, mask);
        if (fln_session_submit(handle, &observation, &result) != FLN_STATUS_OK) failures++;
    }
    double submit_ns = (now_ns() - started) / BENCH_FRAMES;
    started = now_ns();
    for (int i = 0; i < BENCH_FRAMES; i++) {
        if (fln_session_read_latest(handle, &snapshot) != FLN_STATUS_OK) failures++;
    }
    double read_ns = (now_ns() - started) / BENCH_FRAMES;
    CHECK(snapshot.snapshot_sequence == BENCH_FRAMES);
    CHECK(fln_session_release(handle) == FLN_STATUS_OK);
    printf("c-bench frames=%d submit_ns_per_op=%.1f read_latest_ns_per_op=%.1f snapshot_bytes=%zu\n",
           BENCH_FRAMES, submit_ns, read_ns, sizeof(FlnSnapshot));
}

int main(int argc, char** argv) {
    check_metadata();
    check_create_failures();
    check_session();
    if (argc > 1 && strcmp(argv[1], "--bench") == 0) bench();
    if (failures != 0) {
        fprintf(stderr, "c-consumer: %d check(s) FAILED\n", failures);
        return 1;
    }
    printf("c-consumer: all checks passed (abi %u)\n", fln_abi_version());
    return 0;
}
