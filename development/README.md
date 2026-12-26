# Development sources and catalogue tools

Current package: **Beta 2 (`0.2.0-beta.2`)**. See [beta scope](../docs/BETA.md).

For the newer development branch, see [Land choices, tapping and match recovery](LAND-CHOICES.md).
The source receipt describes the released tag. Development builds use separate runtime inputs.

`workspace/` mirrors the authored local development workspace. The snapshot
manifest records the original commit and SHA-256 for every included source file.
The player-facing packaged source remains under `../client/`; download the
Windows release ZIP to install, rather than running this development tree.

The full workspace includes rules/native adapter sources, catalogue mapping,
mechanic-family qualification, generated scenario suites, bounded cold/warm
batch runners, independent evidence validation, installed acceptance checks,
installer/updater fixtures, disabled research and dated development notes.

No owned Arena assets/assemblies, private profiles, raw runtime dumps or full
native evidence archives are included. Those tests require compatible owned
Arena files and the pinned Forge distribution. Historical documentation retains
local Windows example paths and dated counts; use the current public README and
supported list for release status. Review paths and supply explicit runtime
configuration before running any research tool on another PC.

The verified policy is the 370-name `ForgeBackend/bridge_support.json`.
The release separately enables 1,590 experimental names, including paper Darien,
Zombie Horde, coin-flip and creature-combo/copy decks. Paper illustrations are
downloaded and cached locally; no original assets are included here.
The generated experimental overlay
is shipped in `client/ForgeBackend/experimental-admission.json`; it is not a
claim of exhaustive gameplay support. Source and package checks keep these
inventories disjoint and verify their exact dependency hashes. See
[the Moxfield coverage report](../docs/MOXFIELD-COVERAGE.md) for all 50 source
lists and a per-card distinction between smoke tests and named scenarios.
`ForgeBackend/draft_policies/paradox-engine.json` is explicitly research-only.
Its verifier and practice input preserve unfinished work, not passing support.
A source match, construction pass or generated test cannot grant admission.

For player installation/build details see [the developer guide](../docs/DEVELOPMENT.md).
The headless GitHub workflow checks installer, updates, coordinator and display
fixtures without game assets; it cannot prove native gameplay or recipient-PC
installation. The full native/rules evidence has separate documented limits.
