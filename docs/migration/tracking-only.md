# Face-first SDK migration

New integrations should start with the core tracker and add the avatar mapping or transport
they use. The SDK also retains hand and body observations, capture and replay, and lifecycle
helpers. See the [current module inventory](tracking-scope.json) for each Gradle project's
planned disposition and present publication channels.

## Modules transitioning out

The artifacts in this table are still available at their existing coordinates. Treat the table
as a migration notice for new integrations.

| Maven artifact / Swift product | Inbound dependencies and surfaces to migrate | Sequence and consumer path |
| --- | --- | --- |
| `kmp-facelink-pipeline` / `KMPFaceLinkPipeline` | BOM, API reference, source/API checks, Maven and XCFramework publication, Swift manifest. No pipeline-specific runtime dependency in the samples reviewed at the baseline. | Retire orchestration first. Hosts using the AI pipeline can pin the previous release while moving speech, LLM, and avatar orchestration into their application. |
| `kmp-facelink-llm` / `KMPFaceLinkLlm` | Pipeline, BOM, API reference and checks, publish matrix, Swift manifest, Android inference native setup and iOS Foundation Models bridge. | Retire after the pipeline. Keep the old artifact pinned while moving individual providers to an application-owned integration. |
| `kmp-facelink-voice` / `KMPFaceLinkVoice` | Pipeline, Android voice screen and microphone permission, optional iOS voice demo source, BOM, API checks, Swift manifest and XCFramework matrix. The module owns Whisper cinterop and the release workflow installs it. | Retire after the pipeline and removal of voice-only sample dependencies. Hosts can pair a speech provider with their own lip-sync logic. The avatar module retains static mouth mapping. |
| `kmp-facelink-actions` / `KMPFaceLinkActions` | Pipeline, Android action and recording screen, optional iOS demo source, the shared sample framework used on Android and iOS, BOM, API reference and checks, publication and Swift manifest. | Extract tracking recording/playback and preserve the in-memory session contract. Move recording callers to the new coordinate once it ships. Migrate triggers and effects to host code before the actions artifact is removed from the active SDK. |
| `kmp-facelink-interact` / `KMPFaceLinkInteract` | Actions' public dependency, sample-shared mock and interaction demo paths, BOM, API reference and checks, publication and Swift manifest. | Retire after actions. Hosts can connect to their streaming service independently. `kmp-facelink-stream` remains in scope for tracking transport. |

The common packaging checklist for each retirement is settings, the root publishing and
documentation lists, dependency validation, Maven BOM, Swift products, XCFramework build matrix,
public API dumps, CI build/test commands, and sample dependency graphs. The Swift manifest
generator derives binary targets from release assets, so validate the generated manifest
against that release's exact artifacts as well. When changing the excluded iOS demo source list,
update the sample source contract that checks those exclusions.

## Compatibility and rollout

1. Freeze the last release that carries the original SDK surface and verify Maven and SwiftPM
   resolution at that version. The existing release tags and artifacts are the rollback point.
2. Introduce the standalone recording/playback coordinate alongside the existing one.
   Test that frame selection, timestamps, and playback intervals are preserved. Migrate sample
   and SDK callers before removing actions. Keep capture-study storage independent.
3. Retire the orchestration modules in dependency order. Move consumers of affected coordinates
   with a versioned release and explicit migration notes. A tracking-only consumer can continue
   selecting the retained coordinates from the same version.
4. Verify consumer builds using packaged artifacts, including the C bridge and the Unity wrapper.
   Preserve name-based shape mapping, both 52-channel bridge orders, head-transform units, and
   missing observations up to the legacy wire boundary. Verify that the capture privacy rules,
   hand/body APIs, and static avatar mouth mappings still hold.

The repository samples, C bridge, and Unity wrapper provide source-level consumer references.
External installs and usage of published artifacts require separate confirmation before removal.
See the [tracking quality plan](https://github.com/rioX432/KMP-FaceLink/issues/972) for the staged work.
