# Land choices and tapping

This development branch builds on Resume Match from Home. Beta 2 remains the published download.

## Behavior to check

- Play a shockland. **Pay 2 Life** previews the resulting life total. **Enter Tapped** declines the payment. Forge applies any other entry effects.
- Fetch a shockland. The fetch activation and the entry payment are separate decisions. Declining the activation should leave the fetchland available.
- Tap a land with free and paid mana abilities. Check the cost before selecting a color. If two lands can pay, selecting one should leave the other available.
- Cancel or adjust an ordinary X payment before committing. Check the prompt again after a refused payment.
- In a Commander pod, check the starting player and free mulligan information. Inspect a seat, then choose **Follow Turn**.

If the display is interrupted during a direct shockland play from hand, **Resume Match** can reopen the original unanswered prompt while the local Forge session is still alive. The service checks the session, decision token, current position, land identity and payment. It waits for pending moves to settle. Closing Forge ends that session. Network matches and arbitrary mid-resolution choices remain outside this recovery path.

## Developer checks

The [tested runtime inputs](land-choices-runtime.json) identify Arena Client0.1.15161.1351882, Forge 2.0.17-SNAPSHOT from December 25, 2026 and Java 17. The hashes document a local validation run. The public installer retains its own compatibility list and dependencies. This branch contains authored source and tests. It omits game binaries, private card data and the generated 15161 catalogue.

Run these from the repository root on Windows with Python 3.10 or newer and the .NET 8 SDK. Set `ArenaManagedDir` in the environment to the matching local `MTGA_Data/Managed` directory for the caption and pod checks.

```powershell
$env:FORGE_ARENA_TEST_OUTPUT = Join-Path $env:TEMP 'forge-land-checks'
New-Item -ItemType Directory -Force -Path $env:FORGE_ARENA_TEST_OUTPUT | Out-Null
python -B -X utf8 development/workspace/packaging/verify_client_service.py
python -B -X utf8 development/workspace/ForgeBackend/verify_sacrifice_wording.py
$build = Join-Path $env:FORGE_ARENA_TEST_OUTPUT 'build'
dotnet build development/workspace/ChoiceCaptionProbe "-p:SandboxBuildRoot=$build" "-p:ArenaManagedDir=$env:ArenaManagedDir"
dotnet "$build/ChoiceCaptionProbe/bin/Debug/net8.0/ChoiceCaptionProbe.dll"
dotnet build development/workspace/packaging/PodRuntimeProbe "-p:SandboxBuildRoot=$build" "-p:ArenaManagedDir=$env:ArenaManagedDir"
dotnet "$build/PodRuntimeProbe/bin/Debug/net8.0/PodRuntimeProbe.dll"
```

The local rules run covered 54 scenarios, including both choices on all ten shocklands. Rendered checks included Hallowed Fountain entering untapped at 38 from 40 life and a reopened Breeding Pool choice entering tapped at 20 from 20. The four-seat check used the final build. The ten-seat check preceded the last change to direct land recovery. Internet play remains unverified for this update.
