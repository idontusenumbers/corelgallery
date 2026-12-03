# Reference renders

Exports of clipart from the discs made with the original Corel Gallery viewer (not CorelDRAW; its export may not be perfect), used to check the CCX decoder against Corel's rendering (the previews
embedded in each CCX file are only 96 px). They are Corel's artwork, so the files themselves are git-ignored and stay on
your machine; this README is the only file here in the repository.

`corel-wmf/`: WMF (and BMP) exports from the Gallery viewer, named after the CCX file they came from.

| File | Checks |
|---|---|
| BPX (Signs/TRAFFIC), MASK01 (AFRICA/Misc), PUPPETS (AFRICA/Tiles) | Arrowheads: size, and where the tip and the line's end go (STATUS.md, Outlines) |
| COMPU05 (COMPUTER/CPU) | The PostScript fill (`/CircleGrid`): the WMF leaves the shape out; COMPU05.BMP, the viewer's bitmap export, shows the column it lies on plain black (no grid; the viewer probably cannot draw PostScript fills); COMPU05.CMX, a re-export, drops the fill (and is an uncompressed CMX with 32-bit coordinates, which the decoder does not read) |
| SKELETN2 (MEDICAL/Muscskel) | Arrow dots (pullback 0): size and centre match Corel exactly on all 11 |
| Spec_occ-Holiday2-Holifall-SKELETN2 | The Halloween skeleton (no arrows) |
| BUL20128, SPACESHP (WMF, BMP) | The viewer's simple CMYK conversion |
| TXTR-024, LOGO_S (WMF, BMP) | Shading that differs from the previews: matches the viewer |
| EU_VAN4, ALBATRST, BACHWARB, BRAKCYLC, CELPHON2 | Conical fills; CELPHON2 also two-colour blends keeping old stops |
| BIKE0009, season1, TABLE002, CANDL002, DRAGSTER, ACTIV006 | Square fills (season1 and ACTIV006 rotated) |
| FAWN, SYMBL92, C1B, RecycleA, COLOPHN3 | Miter limit; COLOPHN3 also rainbow blends and the stored fill box |

Inkscape reads these (`inkscape FILE.WMF --export-plain-svg`); Corel writes every outline as a polygon or a hairline,
so compare shapes' coordinates, not rendered line widths. Two discs can hold files of the same name: note the folder.

Five earlier references (BIRD657, BIRD669, CORALRFF, OWL_MOON, romn0017; see STATUS.md) were not kept; export them
again into `corel-wmf/` if needed.
