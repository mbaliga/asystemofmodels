# vendor/hyle — canonical verbatim Hyle vendor set

Authored by asom (this README is not vendored). Everything else under this
directory is a byte-for-byte copy of files from the Hyle Design System and is
listed with its sha256 in `HYLE_VENDOR.json`. Never edit a vendored file.

- Source repo: `mbaliga/Hyle-Design-System`
- Source commit: `f2d9d474823500ae77378858d1786e1fa13b3df7`
- Contents: `tokens/{color,control,dimension,motion,shadow,typography}.json`,
  `tokens/MEANING.md`, `fonts/HyleGroteskClassic/*.ttf` (Regular, Medium, Bold,
  Light) and its `LICENSE-NOTE.txt`.

## OFL placeholder finding

Upstream `fonts/HyleDeco/OFL.txt` is a placeholder, not the licence text: it
says "[Full OFL 1.1 legal text to be appended before submission ...]" and names
a `CONFIRM` placeholder copyright holder. It is therefore NOT vendored here.
`HyleGroteskClassic/LICENSE-NOTE.txt` states that the OFL 1.1 applies but does
not itself carry the licence text either.

## Owner decision OD-6

Fix upstream (supply the real OFL 1.1 text), then re-vendor. Until then, only
UNSIGNED CI artifacts (named `...-UNSIGNED-not-for-release`) may carry these
fonts; no signed or released build may bundle them.

## Re-sync procedure

1. Land the upstream change in Hyle and note the new commit.
2. Copy the files verbatim (`cp`, never edit) to the same destinations.
3. Regenerate the manifest: `python3 -I tools/hyle/gen_manifest.py <new commit>`.
4. Run `python3 -I tools/hyle/check_hyle.py --against <hyle checkout>` and
   `python3 -I tools/hyle/check_hyle.py --selftest`.
5. Update every other lane's `HYLE_VENDOR.json` to the same `hyleCommit`
   (the guard requires all fragments to agree).
