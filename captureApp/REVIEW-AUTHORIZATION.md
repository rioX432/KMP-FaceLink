# Source-build and exact-binary run authorization

Performance diagnostics have two independent gates. Ordinary guided capture and stored-take
verification do not require either gate.

## 1. Source-build authorization

After one exact source-readiness packet receives CTO, Face Tracking, Android, and iOS PASS with
blocker zero, one canonical source authorization may be created. It permits building a candidate;
it does **not** permit starting a device diagnostic.

The UTF-8 file uses LF, ends with one LF, and contains exactly:

```properties
packetId=<approved source packet ID>
packetManifestSha256=<approved source packet manifest SHA-256>
sourceManifestSha256=<approved source manifest SHA-256>
```

No comments, blank/extra/duplicate keys, escaping, CRLF, missing terminal LF, uppercase digest, or
whitespace around `=` are accepted. Android consumes it only through:

```text
-Pfacelink.reviewAuthorizationFile=/absolute/path/to/source-authorization.properties
```

iOS consumes the exact same bytes only through `KMP_REVIEW_AUTHORIZATION_FILE`. Both build systems
reject a missing terminal LF before creating a candidate. A normal build leaves Android fields
blank and omits the iOS resource.

## 2. Post-binary run authorization

Freeze the actual APK or complete iOS app bundle, its embedded source authorization, signatures, source
hashes, and build commands in a separate exact-binary packet. The same four roles must review that
one manifest hash. Each role emits a machine-readable status with this exact schema:

```json
{
  "schema_version": 1,
  "reviewer_role": "android",
  "manifest_sha256": "<same exact-binary manifest SHA-256>",
  "verdict": "PASS",
  "blocker_count": 0
}
```

The only accepted roles are `cto`, `face`, `android`, and `ios`. The local issuer
`scripts/issue_facelink_run_authorization.py` verifies every frozen packet component and all four
statuses before using the private P-256 key. Private signing material stays outside Git and review
packets. Android and iOS contain only the uncompressed public key, whose SHA-256 key ID is:

```text
e56a022d8e99eb94af5521b207b8dc2e73228cf7ca00eac9d94c911289c14f1c
```

The issued UTF-8 file contains eight LF-terminated lines in fixed order:

```properties
schema=facelink-run-authorization-v1
platform=android-apk
binaryPacketId=<approved exact-binary packet ID>
binaryPacketManifestSha256=<approved exact-binary manifest SHA-256>
binarySha256=<installed APK SHA-256 or canonical iOS app-bundle content SHA-256>
sourceAuthorizationSha256=<embedded source authorization SHA-256>
signingKeyId=<reviewed public-key SHA-256>
signatureDerHex=<lowercase DER ECDSA signature over the preceding seven lines including LF>
```

`platform` is `android-apk` or `ios-app-bundle`. The app accepts the file only when its canonical
bytes and signature pass, its source-authorization hash equals the embedded build value, and its
binary hash equals the APK/app bundle currently running. Android rejects split-APK installations
because a single reviewed APK digest would not identify the full installed code set.

The performance button starts disabled. The app validates after file selection and again immediately
before camera/offline diagnostic work. A source-authorized candidate with no signed post-binary file
therefore remains non-executable for performance measurement.

## 3. Session-C confirmatory capture authorization

`CHEEK_PUFF_LEARNED_PATCH_CONFIRMATORY_12_V1` is not ordinary guided capture and does not reuse the
performance-diagnostic file. Before it asks for camera permission, Android requires a separate,
canonical LF `session-c-execution-authorization-v1` whose P-256 signature covers, in order:

```properties
schema=session-c-execution-authorization-v1
protocolId=CHEEK_PUFF_LEARNED_PATCH_CONFIRMATORY_12_V1
storageProfile=CANONICAL_RGBA_240X320_V1
sourceClosureSha256=<installed candidate's reviewed source closure>
apkSha256=<installed base APK SHA-256>
executionContractSha256=<pre-binary reviewed source/execution-contract SHA-256 embedded in this APK>
binaryReceiptSha256=<signer-attested final exact-binary packet/receipt SHA-256>
cheekModelSha256=<frozen public cheek-model SHA-256>
mouthControlModelSha256=<frozen public mouth-control SHA-256>
runId=<one approved confirmatory run identity>
expiresAt=<UTC ISO-8601 expiry>
fixture=PRODUCTION
signingKeyId=<reviewed public-key SHA-256>
signatureDerHex=<lowercase DER ECDSA over the preceding thirteen LF-terminated lines>
```

Missing, reordered, stale, wrong-model, wrong-source, wrong-APK, wrong execution contract, or
unsigned files fail before the capacity check, camera request, or capture-store creation.
`executionContractSha256` is compared to the pre-binary reviewed
`BuildConfig.SESSION_C_EXECUTION_CONTRACT_SHA256`; a normal build leaves it blank and therefore fails
closed. The final `binaryReceiptSha256` stays in the P-256-signed authorization together with the
actual APK hash rather than being embedded into the APK, avoiding a binary-hash cycle. The signed
`runId` is passed to `CaptureStore` as its required active-study identity. A restore with a different
run ID fails rather than rotating/generating a new one, leaving the existing active run unchanged.

The Activity repeats the raw-byte verification with a fresh installed APK/source/receipt/model/time
expectation immediately after camera permission returns and before `AndroidCaptureSession` is
constructed. `HOST_TEST_ONLY` is accepted only by host tests; an installed app rejects it. The normal
absent protocol selection and preview-only route remain guided-22 and do not build a Session-C
expectation, hash the APK, read capacity, or parse Session-C bytes.

This enforcement is specific to `CaptureActivity`'s developer Session-C route; it is not a general
SDK-wide execution authority. If a completed guided-22 active run exists, Session C fails without
deleting, replacing, or rotating it. The operator must first export and verify that guided run, then
perform a separately reviewed, non-destructive active-run transition before requesting Session C.

No issuer or approved Session-C exact-binary packet is supplied by this source change. A signed
`PRODUCTION` file therefore cannot be created from this repository alone and source/tests do not
authorize a Session-C device run.

## 4. RGB-D research capture authorization

`CaptureStorageProfile.RESEARCH_RGBD_V1` with protocol `IOS_RESEARCH_RGBD_17_V1` is an opt-in,
default-off research path. No guided-capture route selects it: the Android and iOS guided sessions
refuse it with `configuration`, and the protocol has no public factory. It does not reuse the
performance-diagnostic or Session-C files. Before a research recorder is constructed, and again
before a stored research take is reopened, common code requires a canonical LF
`facelink-rgbd-research-authorization-v1` file whose signature covers, in order:

```properties
schema=facelink-rgbd-research-authorization-v1
protocolId=IOS_RESEARCH_RGBD_17_V1
storageProfile=RESEARCH_RGBD_V1
runId=<one approved research run identity>
purpose=RGBD_RESEARCH_REPLAY_ONLY
rightsReceiptSha256=<reviewed rights/consent receipt SHA-256>
faceDataPolicyReviewSha256=<reviewed Apple Face Data restrictions review SHA-256>
storageScope=APP_CONTAINER_LOCAL_ONLY
accessScope=<named local access scope, no whitespace>
retentionExpiresAt=<UTC yyyy-MM-ddTHH:mm:ssZ>
transfer=NONE
maxTakeBytes=<positive per-take byte cap>
fixture=PRODUCTION
signingKeyId=<reviewed public-key SHA-256>
signatureDerHex=<lowercase DER signature over the preceding fourteen LF-terminated lines>
```

`purpose`, `storageScope` and `transfer` accept exactly one value each, so a file cannot widen them.
An expired retention date, another run ID, a non-reviewed key, a malformed line, CRLF, a missing
terminal LF or a rejected signature is denied before any store method runs: neither the research
manifest nor any payload is opened. A granted reopen also requires the take manifest to carry the
SHA-256 of the same authorization bytes. `SYNTHETIC_TEST_ONLY` is accepted only when a caller passes
`permitSyntheticFixture = true`, which only the common synthetic tests do.

Common code carries no signing key and no accepting verifier. The platform P-256 verifier, the
reviewed key ID, a file-backed research store and any device recorder are not supplied by this
source change, so a `PRODUCTION` research take cannot be recorded or reopened from this repository
alone. The authorization never covers Face ID authentication or enrollment data, which no capture
code reads.
