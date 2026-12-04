# Corel Gallery — status notes

Last updated 2026-11-17. Development notes: design decisions, measurements and known limits.

## What it is / how to work on it
- Java 17+/Swing app (one dependency, ONNX Runtime, for visual keywords), sources in `src/main/java/gallery/`
  (packages below). Lookup tables are TSV resources next to the class that loads them, read with `gallery.Tsv`
  (tab-separated, `#` comments): `codec/corrections.tsv` (fixes for files with mistakes), `catalog/folder-names.tsv`, `catalog/keyword-singulars.tsv` (irregular plurals for the
  keyword tree), `codec/pantone.tsv`, `codec/cmyk-coreldraw.tsv`, `codec/kernel32-args.tsv` (the x86 emulator's stubs). Gradle 9.5.1 wrapper, configuration cache on
  (`gradle.properties`). Build: `./gradlew build` -> `build/libs/CorelGallery.jar`; run
  `java -jar build/libs/CorelGallery.jar` or `./gradlew run`. No unit tests (`test` is NO-SOURCE).
- Testing: there are no unit tests. Earlier work used Xvfb + `java.awt.Robot` for screenshots and key/mouse tests,
  and small probe programs compiled against `build/classes/java/main` that launch `Main` on a full catalog (all 14
  discs, 128,103 items in the default vector view), scroll the grid from a Swing timer and measure frame gaps, GC pauses
  (GC MXBean), per-thread allocation (ThreadMXBean) and JFR allocation samples (drop each thread's first sample: it
  carries all allocation since before the recording). `-Dsun.java2d.uiScale=2` simulates a Retina screen. Those scroll
  probes are not in the repo; recreate as needed. Scrolling from a timer is not the same as a real mouse drag (on macOS
  that goes through the main thread).
- Decoding tools: `src/tools/java/gallery/tools` (own Gradle source set `tools`, not in the app jar; `./gradlew build`
  compiles them). Run with `./gradlew tool -Ptool=<Class> --args="..."` (quote paths with spaces inside --args). They read
  the catalog in ~/.corelgallery, so add the discs in the app first. `RawCmx` reads records independently of the decoder.
  - `RecordCensus`: counts instruction codes and fountain header fields over a sample (found the misread header and the
    text records).
  - `FillDump <path suffix>`: one file's decoded fills beside its raw fountain headers.
  - `PreviewSheet <type|any> <out.png>`: Corel's embedded previews next to our renders.
  - `PreviewScore`: scores gradients against the previews (run before/after gradient changes; 29.2 at 2026-12-02).
  - `GradientHypotheses`: scores alternative fountain rules against the previews (the evidence for the current ones).
  - `PreviewFraming`: how Corel framed the previews (fitted, centred, no margin).
  - `DiscInventory <iso folder>`: file types on the discs, incl. skipped folders; looks for reference vector files.
  - `ThumbnailCheck [files|all] [seed]`: compact thumbnail art vs the full decoder, pixel for pixel, plus memory per
    drawing; on every processor.  `./gradlew thumbnailCheckAll` checks every CCX file.
  - `WiCheck [photos|all]`: the Java .WI decoder vs swi32.dll in the emulator, pixel for pixel, on every processor.
    `./gradlew wiCheckAll` checks every photo.
  - `PreviewCheck [files|all] [sheet files] [seed]`: each CCX file's embedded preview vs our render at 96 px; scores
    shape (inked pixels with no ink at or next to the same place in the other image) and colour (mean difference after
    a 3x3 blur); writes ~/.corelgallery/preview-check.tsv (worst shape first) and a contact sheet preview-check.png.
    Known differences are set aside, marked in the TSV and left off the sheet: files listed in
    `src/tools/resources/gallery/tools/preview-differences.tsv` (file or folder, why: navy-silhouette previews, blend
    letters, page framing) and line art ("line art" or "black and white" style keyword: Corel's
    previews drop thin lines; COLOR_ME and ImagClub are almost all this). Latest run: 20,075 set aside (19,966 line
    art), 83 unexplained files over 0.3. Also set aside: sparse drawings (under a quarter of the pixels inked)
    whose preview has under 70% of our ink, thin coloured lines the preview dropped (486 files; were we missing
    shapes, the preview would have more ink). And navy-silhouette previews, recognised as over a tenth of the
    pixels navy where our render is light (232 files, mostly Japan and China; the Maine flag, really navy, is not).
    After that: 37 unexplained over 0.3, all looked at: framing variants, thin lines the preview dropped, Symbols
    page framing, stale previews (NOTEPAPR, 2ocone1, SPC065). No decoding errors among them.
    `./gradlew previewCheckAll` runs it on every file.  First run (3,000 files): 2,930 under 0.1; the top of the list is
    line art whose previews drop thin lines, stale previews (G1), and real candidates (mojiusi, BUDGET2, BTLNOTE).
  - `RegressionCheck record [files|all] | check`: checksums of every output (render at 256 px, thumbnail at 128 px,
    SVG, PDF, EPS, WMF) per file.  Record a baseline before a change (`./gradlew regressionRecord`, -Pfiles=all for
    every file; stored in ~/.corelgallery/regression-baseline.tsv), check after it (`./gradlew regressionCheck`): it
    lists each output that changed and in which files, and fails the build if any did.  Tools run with 75% of the
    machine's memory (MaxRAMPercentage) and use every processor through `ToolSupport.parallel`. ISO reads are positional
    (`FileChannel`), so threads read the same disc image at once: one lock per image held the full thumbnail check
    to ~25% CPU and 127 s; now ~90% and 60 s.
  - `FeatureIndex [examples]`: the feature table below (counts and example files for every drawing feature).
  - `RecordDump <path suffix> [first] [count]`: one file's records in order (offset, size, code, first bytes), marking
    where the stream stops making sense; found the JumpAbsolute problem.
  - `PantoneTable`: measures the Pantone colours from the previews; its output is `gallery/codec/pantone.tsv`.
  - `ColourSamples [files] [seed]`: how the previews show each file colour (CMYK and RGB), for fitting conversions.
  - `CmykTable <ColourSamples output>`: fits CorelDRAW's CMYK look; its output is `gallery/codec/cmyk-coreldraw.tsv`.
    (`PreviewColours`, shared by these three: one file's colours as its preview shows them, via an ID render.)
- Packages (split 2026-11-17; dependencies only point down this list, no cycles):
  - `gallery.source`: `Source` (+ reusable `Source.Buffer`), `IsoSource`, `FolderSource` (readers).
  - `gallery.drawing`: `Drawing`, `VectorDrawing`, `AnimatedImage` (the format-neutral model).
  - `gallery.codec`: `CcxDecoder`, `CompactDrawing` (thumbnail form of vectors), `GifReader`, `WiDecoder` + `X86Vm`
    (photos).
  - `gallery.catalog`: `Catalog` (index, search, tree, names, dupes API), `ClipartItem`, `CorelIndex` (SEARCH.LST/IDX
    keywords), `WebArt`, `Duplicates`, `DrawingLoader` (loads an item via the catalog; here rather than in codec to avoid
    a cycle).
  - `gallery.export`: `Exporter` (SVG/PDF/EPS/AI/PNG/original; `Exporter.render` makes a transparent ARGB image),
    `WmfWriter` (WMF).
  - `gallery.ui`: `GalleryFrame` (all UI), `ThumbnailCache`, `AppIcon`.  `gallery.Main` is the entry point.
  Only the members other packages need were made public (loadAppIcon, GifReader + read, AnimatedImage constructor,
  VectorDrawing.paint, CcxDecoder.decodeCompact, CompactDrawing).
- Cache policy: never keep code to read caches written by older versions. When a change makes caches incompatible,
  bump the version (`Duplicates.VERSION` for dupes.ser, currently 12) and let them rebuild; the other .ser files have
  no version and are simply discarded when they fail to deserialize (`Catalog.load()` starts over, so the discs have
  to be added again). The package split made the existing caches unreadable on purpose.
- Caches in ~/.corelgallery: catalog.ser (sources + file lists), corel.ser (Corel keywords), names.ser + webart.ser
  (rebuilt together if either is missing), dupes.ser, swi32.dll and icon.png (copied from disc 1, never refreshed by
  Rebuild Indexes). The search index itself is rebuilt in memory at every start, so `folder-names.tsv` edits need no cache
  rebuild. Rebuild Indexes rescans every source but keeps entries of sources that can no longer be opened; catalog.ser is
  the only record of which discs were added. Optional user file ~/.corelgallery/keywords.tsv (path-or-filename TAB words).
  Streams use `Catalog.IO_BUFFER` (64 KiB).

## Features (all done and tested)
- Reads the 14 ISOs directly (ISO9660/Joliet). 216,625 clipart/photo files in the main index (~152.8K ccx, ~60.2K wi,
  ~3.5K jpg) + 829,032 GIFs in the separate web-art store. Full scan ~7 s. Box claims 1M items = 216.6K + 829K GIFs.
- Corel's own keyword DB (Gallery/Programs/SEARCH.LST + SEARCH.IDX on disc 1): 133,257 files, 21,775 keywords.
- Own CCX decoder, exports SVG / PDF / EPS / AI / WMF / PNG / original file. .WI photos decode with a Java port of Corel's swi32.dll (the DLL itself, emulated, as fallback).
- GUI layout: top bar = search field, type filter, **"Only in selected category"** checkbox (off = search everything),
  Search in. Menus: Catalog (Add Discs…, Rebuild Indexes…, Disc Report…, Pause/Resume Visual Keywords, Reset Visual Keywords…), View (Hide
  Duplicates (N), CMYK Colours). Left column: category tree (leaf nodes use the folder icon too)
  with preview, details and export panel under it. Middle: thumbnail grid. Bottom: status line, duplicate progress bar,
  thumbnail-size slider (64–256).
- Tree behaviour: folders merged across discs; counts follow type filter; selecting a folder scopes the search (when the
  scope box is ticked). While searching, the tree shows only folders containing matches (counts = matches; searching runs
  over everything first, scope is applied afterwards). Selecting a grid item selects/expands its category in the tree.
- Quick Look overlay (space or double-click; arrows browse; space/esc/enter close).
- **Clipboard + context menu (newest):** Cmd/Ctrl+C on the grid copies the selected item as an image (`DataFlavor.imageFlavor`;
  vectors rendered transparent at the last PNG size, default 1024 px; bitmaps at native size). Right-click on a cell
  (selects it first; handles pressed+released popup triggers) shows Copy Image, Copy as File (reuses the DragOut transfer
  handler: SVG/PNG/original GIF temp file), Quick Look, Export As > each format (vector formats disabled for bitmaps) and
  Export…. `doExport(Format)` is shared with the Export button.
- Drag-out of a result exports SVG (vector) / PNG (bitmap) / original (GIF) to a temp file.
- Export asks a size only for PNG (SVG 1024 units, PDF/EPS/AI/WMF 576 pt); format auto-switches to PNG for bitmaps and Original
  for animated GIFs.
- Export formats are grouped Vector / Raster in the Export As submenu (disabled heading items, separators); the
  export panel's drop-down is a plain JComboBox listing the formats in that order. `Format.vector` / `group()` /
  `physical()` describe the formats.
- AI = the PDF writer's output with an .ai name: Illustrator files are PDF since AI 9, and Illustrator, Affinity and
  Inkscape open them. PDF/EPS write the transform with 10 significant digits (`exact`) and colours with 4 decimals; before
  2026-12-02 the scale was rounded to 2 decimals (0.1152 -> 0.12: drawings ~4% too large and shifted) and colours to
  2 decimals.
- WMF (`WmfWriter`): placeable WMF, drawing mapped to 30,000 units on its longest side, curves flattened to 0.25 unit,
  even-odd fills (POLYPOLYGON, null pen), outlines as POLYLINEs before or after the fill, the pen carrying the outline's caps and joins (PS_ENDCAP_*,
  PS_JOIN_*); dashed and calligraphic outlines, and outlines inside a PowerClip, as the area they cover. Gradients:
  one band per 8-bit colour step, each the shape intersected (`Area`) with everything from the band's start onwards
  (half-plane / disc), drawn in order so later bands paint over earlier ones. Abutting bands showed seams/moire in
  anti-aliasing viewers. Checked with Inkscape 1.4 on 30 drawings (10 plain, 10 linear, 10 radial): WMF and AI renders
  match the app's own render about as closely as each other; largest WMF 2.3 MB, slowest 0.1 s.
- Long names: `CATALOG.CFG` ("folder,Title", disc roots) and `Longname.cfg` ("file,Long name[,nums]") read at scan time,
  cached in ~/.corelgallery/names.ser. Only disc 1 has them.
- Folder titles: `folder-names.tsv` (~1,100 entries, key = lower-case name, `parent/name` or full path) then
  `Catalog.folderTitle(path)`: CATALOG.CFG, table, then `prettify()`. Optional third column = extra search keywords
  (synonyms, singulars) that are indexed but never shown (9 entries, e.g. `christma` -> "xmas holiday"); `Catalog.lookup`
  does the path / parent/name / name lookup for both maps, `folderTitles()` appends the keywords per path level. This
  replaced the old hard-coded `ALIASES` map (2026-11-17), which also matched bare file base names; keywords now apply to
  folders only. Titles feed the tree and search tokens. Mostly
  verified by contact sheets (all 75 numeric photo folders, ~60 cryptic clipart folders, web-art buttons/finishes); the
  ~500 named photo folders and most other clipart sub-folders are inferred. Weak guesses: ONEHALF, COMP (button),
  BACKGRND tile names (CLIG, ITRI), 600RGRD, TEXTANIM, SEAMLESS M#S/M#B, BN/BX/CT/DN/SR/TP rule shape names.
- Same-folder same-base-name copies (any extension/disc) collapse to one item, preferring vector > wi > tif > png > jpg > bmp
  (only 44 groups). Corel keywords from any copy are kept.
- GIF web art: ~829K GIFs on discs 2–6 (+47 on disc 10) in `WebArt`, persisted at ~/.corelgallery/webart.ser (~19 MB),
  separate filter "Web art (GIF)". Substring search over folder+file name (supports -exclude). Animated GIFs play in preview
  and Quick Look (`GifReader`, `AnimatedImage`; delay 0–10 ms treated as 100 ms). ~0.05% (~400) of GIFs are ALL ZERO BYTES
  in the ISOs tested (viewer says so); not a decoder problem, maybe check another rip.
- Excluded from the index: Setup/, Redist/, Webspice/, Photohse/. Other media on discs not browsed (1,125 TTF, midi, wav,
  avi, ~59K .htm).

## Drawing features on the discs, with examples
Generated 2026-12-02 by `./gradlew tool -Ptool=FeatureIndex` over all 152,822 CCX files (rerun it after decoder changes
and paste the output over these tables). "CCX files" counts files using the feature; examples come from different
folders where possible, as `disc:path` (open them in the app by searching the file name). Status: Done = drawn and
exported; Approximated = drawn, but not as CorelDRAW does; Not done = missing from the drawing.

| Feature | Status | CCX files | Examples |
|---|---|---|---|
| Solid fill | Done | 148,136 | `GALLERY1M11:Clipart/HOME/Housfurn/BIT0~100.CCX`<br>`GALLERY1M11:Clipart/FOOD/Fish/SALMON2.CCX`<br>`GALLERY1M13:Clipart/PEOPLE/Men/PE002854.CCX`<br>`GALLERY1M14:Clipart/Symbols/Yellow/JAPAN212.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Hockey/HOCKEYG.CCX` |
| Outline | Done | 53,453 | `GALLERY1M11:Clipart/HOME/Housfurn/BIT0~100.CCX`<br>`GALLERY1M11:Clipart/FOOD/Fish/SALMON2.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Hockey/HOCKEYG.CCX`<br>`GALLERY1M13:Clipart/Spec_occ/Holiday2/Holichrs/R09.CCX`<br>`GALLERY1M12:clipart/Police/TRAFFIC/Vehicles/2vcsp2db.CCX` |
| Outline drawn behind its fill | Done | 15,733 | `GALLERY1M11:Clipart/Maps/EUROPE/Spain9.CCX`<br>`GALLERY1M11:Clipart/FOOD/Food2/FOOD293.CCX`<br>`GALLERY1M10:Clipart/Char_set/Fancy/FANCY022.CCX`<br>`GALLERY1M12:clipart/Misc/COOPER1/ANIMALS/POKCAT6.CCX`<br>`GALLERY1M09:Clipart/Asia/ASIAPPL/CBOY1.CCX` |
| Pantone colour (colour model 1) | Done (colours measured from the previews) | 118 | `GALLERY1M13:Clipart/Signs/TRAFFIC/DPX.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Individl/ROLL3.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Water/SURFER.CCX`<br>`GALLERY1M11:Clipart/INDUSTRY/FORKLFT2.CCX`<br>`GALLERY1M13:Clipart/SPACE/Shuttles/COLUMBAC.CCX` |
| Outline with butt (flat) ends | Done (thinner than a pixel: round) | 49,098 | `GALLERY1M11:Clipart/HOME/Housfurn/BIT0~100.CCX`<br>`GALLERY1M11:Clipart/FOOD/Fish/SALMON2.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Hockey/HOCKEYG.CCX`<br>`GALLERY1M13:Clipart/Spec_occ/Holiday2/Holichrs/R09.CCX`<br>`GALLERY1M12:clipart/Police/TRAFFIC/Vehicles/2vcsp2db.CCX` |
| Outline with square ends | Done | 628 | `GALLERY1M13:Clipart/Spec_occ/Christma/SKIER1.CCX`<br>`GALLERY1M13:Clipart/Prehist/Dinosaur/DINO_EGG.CCX`<br>`GALLERY1M10:Clipart/Crests/EUROPE/TIROL.CCX`<br>`GALLERY1M10:Clipart/Fam_tree/Animals/Ln_Demi.CCX`<br>`GALLERY1M10:Clipart/Charts/BOTTLES.CCX` |
| Outline with mitred corners | Done (5.5 degree miter limit, from the viewer's exports) | 44,336 | `GALLERY1M11:Clipart/HOME/Housfurn/BIT0~100.CCX`<br>`GALLERY1M11:Clipart/FOOD/Fish/SALMON2.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Hockey/HOCKEYG.CCX`<br>`GALLERY1M13:Clipart/Spec_occ/Holiday2/Holichrs/R09.CCX`<br>`GALLERY1M12:clipart/Police/TRAFFIC/Vehicles/2vcsp2db.CCX` |
| Outline with bevelled corners | Done | 5,284 | `GALLERY1M10:Clipart/Charts/TRAINGRF.CCX`<br>`GALLERY1M10:Clipart/Char_set/Fancy/FANCY022.CCX`<br>`GALLERY1M11:Clipart/Insects/Flying/FLYIN002.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Individl/matador1.CCX`<br>`GALLERY1M13:Clipart/PEOPLE/MISC/MISC0022.CCX` |
| Dashed outline | Done | 617 | `GALLERY1M11:Clipart/Maps/MIDEAST/Yemen9.CCX`<br>`GALLERY1M11:Clipart/Maps/USA/KANSASCY.CCX`<br>`GALLERY1M10:Clipart/Charts/CARC.CCX`<br>`GALLERY1M11:Clipart/Maps/EUROPE/BALTCSEA.CCX`<br>`GALLERY1M10:Clipart/Dental/Teeth/CROWN.CCX` |
| Calligraphic pen (nib stretched or turned) | Done (exports: the outline as a filled shape) | 2,198 | `GALLERY1M09:Clipart/Awards/Ribbons/SYMB531.CCX`<br>`GALLERY1M13:Clipart/PEOPLE/Humorous/HUMOR188.CCX`<br>`GALLERY1M10:Clipart/Char_set/Medievl0/MCR.ccx`<br>`GALLERY1M13:Clipart/PEOPLE/Bus_men/MANFRONT.CCX`<br>`GALLERY1M09:Clipart/Animals/Wild/WEASEL.CCX` |
| Arrowheads | Done (checked against Corel Gallery exports) | 101 | `GALLERY1M10:Clipart/Charts/CLOCKS.CCX`<br>`GALLERY1M13:Clipart/Signs/TRAFFIC/DPX.CCX`<br>`GALLERY1M11:Clipart/MEDICAL/Endocrin/PANCREA3.CCX`<br>`GALLERY1M13:Clipart/PEOPLE/Bus_men/BOSSBACK.CCX`<br>`GALLERY1M11:Clipart/MEDICAL/Muscskel/cranium2.CCX` |
| Linear fountain fill | Done | 3,607 | `GALLERY1M10:Clipart/Char_set/Fancy/FANCY022.CCX`<br>`GALLERY1M11:Clipart/Insects/Flying/FLYIN002.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Individl/matador1.CCX`<br>`GALLERY1M13:Clipart/PEOPLE/MISC/MISC0022.CCX`<br>`GALLERY1M10:Clipart/COMMUNIC/Hands/HANDS067.CCX` |
| Linear fountain with edge pad | Done | 988 | `GALLERY1M10:Clipart/Charts/CARC.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Vans/EU_VAN4.CCX`<br>`GALLERY1M10:Clipart/BORDERS/FRAMES/FRAME082.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Misc/SUBMRIN2.CCX`<br>`GALLERY1M11:Clipart/Office/Supplies/STUFF080.CCX` |
| Radial fountain fill | Done | 755 | `GALLERY1M13:Clipart/PEOPLE/MISC/MISC0022.CCX`<br>`GALLERY1M10:Clipart/Designs/DECOR4.CCX`<br>`GALLERY1M09:Clipart/Birds/Watrfowl/ALBATRST.CCX`<br>`GALLERY1M09:Clipart/Birds/Songbrds/BACHWARB.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Cycling/BIKE0009.CCX` |
| Radial with centre offset | Done | 541 | `GALLERY1M10:Clipart/Designs/DECOR4.CCX`<br>`GALLERY1M09:Clipart/Birds/Watrfowl/ALBATRST.CCX`<br>`GALLERY1M09:Clipart/Birds/Songbrds/BACHWARB.CCX`<br>`GALLERY1M13:Clipart/Science/Symbols/PYRENE.CCX`<br>`GALLERY1M11:Clipart/Office/Supplies/STUFF057.CCX` |
| Radial with edge pad | Done | 217 | `GALLERY1M10:Clipart/Designs/DECOR4.CCX`<br>`GALLERY1M09:Clipart/Birds/Watrfowl/ALBATRST.CCX`<br>`GALLERY1M09:Clipart/Birds/Songbrds/BACHWARB.CCX`<br>`GALLERY1M13:Clipart/Science/Symbols/PYRENE.CCX`<br>`GALLERY1M11:Clipart/Japan/Newyear/Usagi_3.CCX` |
| Conical fountain fill | Done (checked against the viewer's exports) | 107 | `GALLERY1M14:Clipart/TRANSPOR/Vans/EU_VAN4.CCX`<br>`GALLERY1M09:Clipart/Birds/Watrfowl/ALBATRST.CCX`<br>`GALLERY1M09:Clipart/Birds/Songbrds/BACHWARB.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Service/BRAKCYLC.CCX`<br>`GALLERY1M10:Clipart/COMMUNIC/Telephne/CELPHON2.CCX` |
| Square fountain fill | Done (rotated squares: size open) | 30 | `GALLERY1M13:Clipart/SPORTS/Cycling/BIKE0009.CCX`<br>`GALLERY1M09:Clipart/Cards/Christma/season1.CCX`<br>`GALLERY1M11:Clipart/HOME/Furnitre/TABLE002.CCX`<br>`GALLERY1M13:Clipart/Spec_occ/Christma/Xmasmisc/CANDL002.CCX`<br>`GALLERY1M13:Clipart/SPORTS/Vehicles/DRAGSTER.CCX` |
| Custom fountain, 3+ colours | Done | 950 | `GALLERY1M13:Clipart/SPORTS/Individl/matador1.CCX`<br>`GALLERY1M13:Clipart/Science/Equipmnt/FLASK001.CCX`<br>`GALLERY1M10:Clipart/FANTASY/saucer.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Vans/EU_VAN4.CCX`<br>`GALLERY1M10:Clipart/Char_set/Greek3/OMICORN.CCX` |
| Two-colour fountain storing both stops at 0 | Done (blends fully) | 135 | `GALLERY1M13:Clipart/Spec_occ/Misc/FIREC002.CCX`<br>`GALLERY1M11:Clipart/Japan/Design/ship-3.CCX`<br>`GALLERY1M11:Clipart/Office/Watermrk/WATRM203.CCX`<br>`GALLERY1M10:Clipart/Char_set/Pool/POOL0001.ccx`<br>`GALLERY1M13:Clipart/SPORTS/Hockey/HOCKY001.CCX` |
| Shapes inside 'proc' chunks | Done (drawn in place) | 74 | `GALLERY1M09:Clipart/AFRICA/Tiles/BUCK01.CCX`<br>`GALLERY1M10:Clipart/Charts/PLTNCHRT.CCX`<br>`GALLERY1M11:Clipart/FISH/JUMPFISH.CCX`<br>`GALLERY1M10:Clipart/FAITH/CHOIR.CCX`<br>`GALLERY1M09:Clipart/AFRICA/Eastereg/EASTEG15.CCX` |
| JumpAbsolute over an embedded bitmap | Done (followed) | 159 | `GALLERY1M10:Clipart/Fam_tree/Inanimat/Wp_Crsd6.CCX`<br>`GALLERY1M09:Clipart/Bonus/13-06/spsi330d.CCX`<br>`GALLERY1M14:Clipart/Xtra/13-06/spsi360d.CCX`<br>`GALLERY1M09:Clipart/Bonus/05-11/peca114d.CCX`<br>`GALLERY1M09:Clipart/Bonus/04-10/nasi140d.CCX` |
| JumpAbsolute over a 'proc' | Done (not followed) | 74 | `GALLERY1M09:Clipart/AFRICA/Tiles/BUCK01.CCX`<br>`GALLERY1M10:Clipart/Charts/PLTNCHRT.CCX`<br>`GALLERY1M11:Clipart/FISH/JUMPFISH.CCX`<br>`GALLERY1M10:Clipart/FAITH/CHOIR.CCX`<br>`GALLERY1M09:Clipart/AFRICA/Eastereg/EASTEG15.CCX` |
| Embedded bitmap, 1-bit | Done | 129 | `GALLERY1M09:Clipart/Bonus/13-06/spsi330d.CCX`<br>`GALLERY1M14:Clipart/Xtra/13-06/spsi360d.CCX`<br>`GALLERY1M09:Clipart/Bonus/05-11/peca114d.CCX`<br>`GALLERY1M09:Clipart/Bonus/04-10/nasi140d.CCX`<br>`GALLERY1M14:Clipart/Xtra/03-09/plca001d.CCX` |
| Embedded bitmap, 24-bit RGB | Done | 2 | `GALLERY1M09:Clipart/Bonus/12-05/spab007d.CCX`<br>`GALLERY1M09:Clipart/Bonus/13-06/spsi300d.CCX` |
| Embedded bitmap, 8-bit palette | Done | 2 | `GALLERY1M09:Clipart/Cards/Birthday/abstract.CCX`<br>`GALLERY1M09:Clipart/Cards/Congratu/home.CCX` |
| Bitmap inside a 'proc' (a fill's tile) | Done: used by the fill, not drawn in place | 6 | `GALLERY1M10:Clipart/COMPUTER/Internet/netsurf.CCX`<br>`GALLERY1M10:Clipart/FAITH/nat_2.CCX`<br>`GALLERY1M10:Clipart/Fam_tree/Template/BOOKPLA3.CCX`<br>`GALLERY1M13:Clipart/TOOLS/Power/ORBITSND.CCX`<br>`GALLERY1M10:Clipart/COMPUTER/Internet/surferA.CCX` |
| Texture / pattern fill (fill types 6, 7, 10, 11) | Done (PostScript fill, 1 shape: outline only, as Corel's WMF export leaves it out) | 38 | `GALLERY1M10:Clipart/Fam_tree/Inanimat/Wp_Crsd6.CCX`<br>`GALLERY1M10:Clipart/Charts/PLTNCHRT.CCX`<br>`GALLERY1M11:Clipart/FISH/JUMPFISH.CCX`<br>`GALLERY1M09:Clipart/BUILDING/Residnl/VCTORIAN.CCX`<br>`GALLERY1M10:Clipart/BORDERS/Animals/TURTLE.CCX` |
| Text (codes -20/-21, -65, -70..-73, -85, -98..-102) | Done (as outlines; disc and system fonts) | 1,732 | `GALLERY1M11:Clipart/Maps/EUROPE/Spain9.CCX`<br>`GALLERY1M11:Clipart/Maps/Contnent/sa.CCX`<br>`GALLERY1M11:Clipart/FOOD/MENUS/takeout.CCX`<br>`GALLERY1M11:Clipart/Maps/CNTLAMER/BELIZBAS.CCX`<br>`GALLERY1M11:Clipart/Maps/ASIA/SPRATLY.CCX` |
| Embedded object (codes -22/-23) | Done (a pattern tile's art, drawn in the tile) | 13 | `GALLERY1M10:Clipart/Charts/PLTNCHRT.CCX`<br>`GALLERY1M11:Clipart/FISH/JUMPFISH.CCX`<br>`GALLERY1M09:Clipart/BUILDING/Residnl/VCTORIAN.CCX`<br>`GALLERY1M10:Clipart/BORDERS/Animals/TURTLE.CCX`<br>`GALLERY1M09:Clipart/Cards/Christma/CARD08.CCX` |
| BeginProcedure / EndSection (codes -17/-18) | Ignored | 74 | `GALLERY1M09:Clipart/AFRICA/Tiles/BUCK01.CCX`<br>`GALLERY1M10:Clipart/Charts/PLTNCHRT.CCX`<br>`GALLERY1M11:Clipart/FISH/JUMPFISH.CCX`<br>`GALLERY1M10:Clipart/FAITH/CHOIR.CCX`<br>`GALLERY1M09:Clipart/AFRICA/Eastereg/EASTEG15.CCX` |
| PowerClip container | Done (contents clipped) | 56 | `GALLERY1M09:Clipart/AFRICA/Tiles/BUCK01.CCX`<br>`GALLERY1M10:Clipart/FAITH/CHOIR.CCX`<br>`GALLERY1M09:Clipart/AFRICA/Eastereg/EASTEG15.CCX`<br>`GALLERY1M10:Clipart/Char_set/Cartoon/C.CCX`<br>`GALLERY1M09:Clipart/AFRICA/Dolls/ALIEN07.CCX` |
| Lens (glass: partly transparent fill) | Done (EPS, WMF: mixed toward white) | 30 | `GALLERY1M09:Clipart/AIRCRAFT/Misc/s-126.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Cars/EUCAR1.CCX`<br>`GALLERY1M11:Clipart/Flags/Flyflag/macedonf.CCX`<br>`GALLERY1M14:Clipart/TRANSPOR/Trucks/EU_TRUK6.CCX`<br>`GALLERY1M14:Clipart/TRAVEL/Misc/CARAVAN1.CCX` |
| Ellipse / Rectangle records (codes -66/-68) | Not done | 0 | none on the discs |
| Clipping regions (codes -88..-90) | Not done | 0 | none on the discs |
| Undecodable (embedded preview shown instead) | Fallback | 0 | none on the discs |

| Other formats | Status | Examples |
|---|---|---|
| .WI photo (Java port of swi32.dll; the DLL in the x86 interpreter for anything else) | Done | `GALLERY1M04:Photos/103000/103000.wi`<br>`GALLERY1M04:Photos/104000/104000.wi`<br>`GALLERY1M04:Photos/105000/105000.wi`<br>`GALLERY1M04:Photos/106000/106000.wi`<br>`GALLERY1M04:Photos/107000/107000.wi` |
| TIFF / BMP bitmap | Done | `GALLERY1M01:Frames/F_matts/FORMM000.TIF`<br>`GALLERY1M01:Frames/Formal/FORML002.TIF`<br>`GALLERY1M01:Frames/Fun/FUNF0002.TIF`<br>`GALLERY1M01:IMGLISTS/3PENGUIN.BMP`<br>`GALLERY1M01:Objects/Computer/CD.TIF` |
| JPEG photo | Done | `GALLERY1M02:DIGAD/ANIMSCAP.JPG`<br>`GALLERY1M03:WEBART/BACKGRDS/TILES/ANIMALS/BEAR1.JPG`<br>`GALLERY1M03:WEBART/BACKGRDS/TILES/DESIGN/ARCHBLU.JPG`<br>`GALLERY1M03:WEBART/BACKGRDS/TILES/FOOD/APPLES.JPG`<br>`GALLERY1M03:WEBART/BACKGRDS/TILES/MARBLE/AMBROSIL.JPG` |
| Animated GIF web art | Done (plays in preview and Quick Look) | `GALLERY1M03:WEBART/ANIMATED/ARROWS/ACCENT27.GIF`<br>`GALLERY1M03:WEBART/ANIMATED/ARROWS/ACCENT28.GIF`<br>`GALLERY1M03:WEBART/ANIMATED/ARROWS/ARROW.GIF`<br>`GALLERY1M03:WEBART/ANIMATED/ARROWS/ARROW01A.GIF`<br>`GALLERY1M03:WEBART/ANIMATED/ARROWS/ARROW01B.GIF` |

## Thumbnails and scrolling (rewritten 2026-11-17)
- `ThumbnailCache` keeps two tiers for a window around the scroll position, set by `GalleryFrame.updateWanted()` on every
  viewport change: decoded **art** for the visible page + `PRELOAD_PAGES` (40) ahead in the scroll direction and up to
  `KEEP_PAST_PAGES` (40) behind (never more pages behind than ahead; near the end of the list fewer are kept), and
  **rasters** only for the visible page + `RASTER_AHEAD_PAGES` / `RASTER_BEHIND_PAGES` (2 each). Everything else is evicted.
  Direction = last scroll direction (down after new results or a size change). Work order: painted cells first (`urgent`),
  then visible, then ahead nearest first; work outside the current window is skipped. No pause during fast scrolling
  (tried and removed). Render threads = cores − 1.
- Art: CCX/CMX -> `CompactDrawing`, thumbnails only (exports, copy, drag-out, preview and Quick Look always decode a
  full `VectorDrawing`). Three arrays: `data` (segment types 2 bits each, then coordinates as zigzag varint deltas from
  the previous x/y, restarting at 0 for each shape: lossless, ~1.07 B per coordinate instead of 2), `index` (per shape:
  first segment, first coordinate byte), `paint` (fill Paint + `VectorDrawing.Pen` per shape, built at
  decode time). The PathIterator decodes as it walks; one reusable Shape/PathIterator per draw.
  ~13 KB per drawing (13.6 KB held with pool slack; old layout ~25 KB). Renders pixel-identically to `VectorDrawing`: every CCX file
  (152,731; 91 more are undecodable and show their preview) at 64/128/256 px, with drawings rebuilt in recycled
  arrays (`./gradlew thumbnailCheckAll`, 2026-12-03: 0 mismatches, 60 s on 14 threads).
- Art array pool (`CompactDrawing.Pool`, static, 32 MB cap across types): sizes rounded up to quarter-power-of-two
  classes (≤25% slack; ~14 KB held per drawing). `ThumbnailCache.releaseArt` recycles art when its entry leaves the
  table, under `lock` and only if no render thread is busy on it; otherwise the render thread recycles it when it
  finishes. A recycled drawing's arrays are nulled, so any use after recycling fails loudly (the item shows `BROKEN`). Bitmaps -> the original if it fits, else a copy shrunk to exactly the drawn
  size (`ThumbnailCache.Bitmap`, `reduced` flag); a copy too small for the current size counts as missing and is reloaded
  from the original, so bitmaps are never enlarged unless the original is smaller. Unloadable -> `BROKEN` (grey crossed box).
- `CcxDecoder` parses once and feeds a `Sink` (`PathSink` -> VectorDrawing with pre-sized Path2D; `CompactDrawing.Builder`).
  Per render thread: `CcxDecoder.Scratch` (Inflater + page buffer) and `Source.Buffer` (IsoSource reads into it). Solid
  fills and colours are shared via small direct-mapped caches (`Fill.solid`, `VectorDrawing.color`); pens are made once
  per file.
- Rasters: TYPE_INT_ARGB_PRE (Metal's format: no conversion on upload), reused from a pool capped at 32 MB. Entry table is
  UI-thread only; finished rasters are published through `SwingUtilities::invokeLater`; eviction uses generation stamps.
- Retina: the grid, preview pane and Quick Look read the scale from the paint Graphics2D and render at device resolution,
  drawn 1:1 (`drawImageCentred`, `drawDeviceImage`). `setSize(logical, scale)`; margins and the broken-X stroke scale too.
  A raster drawn for a smaller size is shown centred at its own size, never stretched; a larger one is shrunk.
  Verified only with `-Dsun.java2d.uiScale=2`, not on a real Retina screen.
- Measured (20 s scripted scroll, slow + fast, both directions): allocation 27.6 GB -> ~2.8 GB, GC pauses 59 -> ~0 slow
  and 9–15 fast (max ~7 ms), worst fast frame 44–66 -> 33–46 ms; remaining slow frames do not coincide with GC: the UI
  thread waits on Java2D's Metal upload of new thumbnails (MTLSwToSurfaceBlit). Same at uiScale 1 and 2.
- Art pool + delta encoding (2026-12-02), headless probe driving the real `ThumbnailCache` (page 40, one page every 40 ms
  for 400 pages): allocation ~773 MB -> ~298 MB, GCs 1–2 -> 0. The rest is decoding (inflate, parse) and Java2D
  per-draw objects. A stress run of 600 random jumps followed by a pixel check of the settled window found no
  corrupted thumbnails.

## Hide duplicates (Duplicates.java, cached ~/.corelgallery/dupes.ser, `VERSION` constant currently 12)
Why: the same drawing exists in many folders/discs, and byte hashes differ (e.g. HOME/Furnitre/NWAGE379 13,624 B has real
curves; HOME/Housfurn/NWAGE379 27,050 B is ~16x more straight segments at a different scale). The DISP previews are NOT
byte-identical (≈24% of pixel bytes differ though palette matches), so matching is perceptual.
- DISP chunk of each CCX: 4-byte prefix, BITMAPINFOHEADER, 256x4 palette, 8-bit bottom-up pixels, 96x96 (10,284 B). Phase 1
  reads a 64 KB prefix of each file (whole file if DISP is cut off) in parallel per source (sorted by ISO LBA for sequential
  reads) and builds a `Preview`: 32x32 ink thumbnail (255−luma), 4x4 RGB thumbnail, 64-bit aHash. Flat previews skipped.
- Phase 2 candidates: 4 interleaved 16-bit hash slices (Hamming ≤3) filtered by `similar` (ink diff ≤0.35, colour diff ≤20;
  buckets >20,000 only compare hash-order neighbours) + direct pairing of files with the same base name (groups of 2–60,
  not same source+folder). (32-table LSH was far too slow: >5 min.)
- Phase 3 full-res compare of candidate pairs: strong ink share, count of differing pixels, mean colour diff, with 3x3
  min/max tolerance on luminance and min-channel. `accept()`: colour ≤60 (same name) / ≤24; same name ⇒ strong ≤0.06;
  different name ⇒ strong ≤0.005 and ≤12 px differ. Different-name files in the same source+folder are NEVER merged
  (alphabets, calendar days, symbol sets).
- Phase 4: union-find clusters, then a greedy keeper: best by (decodes OK, −curve fraction, −shapes, segments, sourceId, path);
  only members directly matched to the keeper are hidden (avoids chains through hub items).
- Tunable via -D: gallery.dupInk, dupColor, dupSame, dupColorSame, dupColorInk, dupOther, dupPixels. Test hook
  `Duplicates.PAIR_DEBUG`.
- Result on all 14 discs: ~29 s, 24,719 files hidden in 23,857 groups. Reported pairs NWAGE850 and NWAGE878
  (Cartoons/Cartobje disc 10 vs HOME/Furnitre disc 11) now group, keeper HOME/Furnitre.
- Known limits: Symbols colour sets with near-identical line-art previews can collapse (Blue/Green/Red); previews that
  differ by a tiny glyph can be treated as identical; some true dups with different file names are missed (CAKE01 vs
  NA0541, SPACE01 vs NA1351).
- Iterations that failed (don't repeat): exact DISP MD5; 16x16 thumbnails (hid 28K, groups up to 2,340); luminance-only
  tolerant check (missed yellow-on-white); Hamming ≤8; 32-table random LSH.

## CCX decoder facts, validated against Corel's own WMF exports
Method: render .CCX with our decoder and Corel's WMF export via LibreOffice, compare pixels. Five references (BIRD657,
BIRD669, CORALRFF, OWL_MOON, romn0017): mean abs diff 1.3–3.5 of 255. File = RIFF CDRX with chunks cont, ccmm, DISP, pack
(u32 length, 'CPng', zlib at +12), LIST.
1. Path node types: 0x00 move, 0x40 line, 0xC0 control, 0x80 curve end; a cubic is C0, C0, 80.
2. Pens: rpen with flags&2 carry a 2x3 matrix (width scaled by sqrt|det|) and the outline is painted BEHIND the fill;
   flags 1 pens are centred over the fill.
3. CMYK->RGB: R = 255*(1−C−K), clamped at 0: the Gallery viewer's look, the default. CorelDRAW showed CMYK
   differently (View > CMYK Colours offers both; see Colour models).
4. 'proc' chunks (EASTEG02, disc 9 Clipart/AFRICA/Eastereg) hold the real shapes; decoder descends into them and frames
   by the union of item bounds. Untested how many files use proc.
   Framing (2026-12-03, decided with the user): every drawing is framed by what it shows, so it fills its frame
   with no margin and nothing cropped (clipart is placed in other documents): fills and outlines, each outline's
   box grown by half its width, and for mitred, square-ended and calligraphic outlines at the edge the exact
   stroked outline (`CcxDecoder.shown`; THERM_CD's mitred corner reached 7% past the half-width box; 0 of 152,729
   files cropped now). Rounded out to whole units so the full and thumbnail decoders agree (all files match).
   Speed: exact curve bounds are costly, so a shape is measured exactly only when its control-point box is not
   already inside the frame so far (the biggest first), and spurs are looked for only after a quick test without
   allocating (identical output on all 152,820 files with and without it). Against the decoder before this work
   (97ad0d0), thread CPU time for 8,000 files: decoding +30%, thumbnail decode and draw at 128 px +11%.
   The BeginPage (-9) box is used only for a drawing that shows nothing. It was considered as the frame for
   templates (greeting cards, calendar pages, character sets, where the page might matter), but in all of those
   sets it equals the artwork's own box (shown/page area 1.00), except 37 alphabet letters whose page is a whole
   sheet; so there is no exception. Earlier rules (page box unless 5% off; invisible shapes and text boxes counted,
   as Corel's previews do) matched the previews better in places but left margins and could crop.
   Spurs: filled shapes without an outline lose zero-width spurs reaching far outside them (out and back along one
   line, `withoutSpurs`): on 39 alphabet letters (A3, X3, K1...) each blend step ran one to the page corner, which
   Corel's previews show as a streak and which stretched the box, leaving the letter in a corner. Inner spurs are
   left alone. A ring of only two points (a line out and back with nothing else, K2's blend steps) covers nothing
   and is dropped too. 300-file sample: no visible change elsewhere; 12 files' exports lose the invisible spur points.
   Flat fills: a filled shape with no outline whose points all lie on one horizontal or vertical line covers
   nothing, but Windows (so CorelDRAW and its previews) drew such a polygon as a one-pixel line; GOLF1's sky is
   hundreds of them, a blend CorelDRAW showed as a gradient. The decoder now draws them as hairlines (pen width 0) in
   their fill colour: against the previews 325 files better, 37 worse (mostly framing from the outline-width change).
   Hairlines export as the thinnest line each format has: PDF/EPS width 0, SVG 1px with
   vector-effect="non-scaling-stroke" (was 0.01 units, near invisible), WMF a pixel at 96 dpi at the stated size (a
   width of 0, Windows' cosmetic pen, is lost by Inkscape; 1 WMF unit was a fraction of a pixel). Checked by rendering
   GOLF1, THERM_CD, A3, EUCAR23 and WOMAN09 in every format: SVG and WMF in Inkscape, PDF, AI and EPS in Ghostscript.
   Fill rule checked (2026-12-03): non-zero instead of even-odd is worse for 11,346 files, better for 890 (most only
   nearer to navy-silhouette previews); dropping repeated subpaths helps BRD20074 and breaks BLD00044, so neither.
   BRD20074 (Symbols, 8 colours): its scroll ends are subpaths that cancel out even-odd; the Gallery viewer's WMF
   export (reference/corel-wmf/BRD20074.WMF) draws only the bracket, as we do; the preview shows only their edges.
   Corrections for files with mistakes in them: `src/main/resources/gallery/codec/corrections.tsv` (length, CRC-32,
   correction, file, why), applied as a file is decoded (matched by bytes; only files of a listed length are
   checksummed). Kinds: `pen-width <stored>=<new>`; `hide`, which leaves the file out of the catalog (the index
   reads only files of a hidden length to check): TRAV0004 and LNDM0081, every point at x = 0, squashed flat. BORD10_: 15 outlines stored 233 wide (74 units drawn) around
   30-70 unit shapes beside the file's 12-20, black blobs with mitred spikes in Corel's renders too; set to 12.
   A general rule was tried and dropped: outlines wider than their shape and over 8x the file's median catch 607
   files, and in the strongest (PEACOCK1, QUEENT, ASTER) they are deliberate (behind fills, dots).
5. -111 JumpAbsolute (226 files, 366 jumps; fixed 2026-12-02): u32 file offset counted from the 'pack' chunk's own header
   (where the page block would start in an uncompressed CMX). 187 jumps skip an embedded bitmap's LIST chunk, which the
   decoder used to read as records, ending the drawing there: honouring them recovered 3,042 shapes in 52 files (e.g.
   TRAVEL/Landmark/DALLAS 78 -> 1,268), 45 closer to Corel's preview and none further. The other 179 jump over a 'proc'
   chunk; those are NOT taken: skipping them empties drawings (AFRICA/Art/HIPPOT2 170 shapes -> 0) that Corel's previews
   show complete.
rotl entries (12 B): [running id, 1, colour idx, 1, pen idx, 1].

## Text (added 2026-12-02)
1,732 files (1.1%; maps, cards, menus), ~103,900 runs. Record names from libcdr's CMXDocumentStructure.h; libcdr reads
none of them, so the layouts were worked out from the files (`TextSeq`, `TextCensus`, `StyleKinds` in the scratch work;
`RecordDump` in the repo). Each text is stored twice: a text stream for editing (-20/-21 Begin/EndTextStream, -98
TextFrame, -99/-100 Begin/EndParagraph, -101 CharInfo, -102 Characters: ignored) and a text object, which is drawn:
- -70/-71 Begin/EndTextObject; -72 BeginTextGroup: rendering attributes (solid fill 102,877, fountain 2, outline only
  262), matrix (u16 type; if > 1, six LE doubles: text units -> CMX units, y up), box; -73 EndTextGroup. Only -85 and
  -65 occur inside; 102,726 groups have one run, a few hundred up to 56 (text fitted to a path).
- -85 SetCharStyle: u8 flags; flags & 1: 6 bytes; flags & 2: u16 (the run's offset in the text); then u16 font (1-based
  in 'rfnt'), u16 size (text units, = em size), s32 character angle (0.1 degree; text on a path: e.g. COLPHN53), u8.
  Size 0 occurs (DAY00003's "00" placeholders): not drawn, as in Corel's preview.
- -65 DrawChars: u16 n, n characters (Windows-1252 codes widened to 16 bits: 0x80-0x9F mapped; a few Mac-made files
  use Mac Roman: 0xD5 occurs only as an apostrophe, in 5 files such as FTHR_DAY, so it is read as ’; the header can't
  tell them apart, its OS string always says Windows 3.1), n x (s16 x, s16 y) origins (text units, y up; lines
  of a paragraph differ in y). Length exactly 2 + 6n in all 103,888.
- 'rfnt' (resource chunk after the page): entries of u16 name length, name (NUL-terminated), u16, u16 style, 10 bytes
  PANOSE. Style: 0x10 regular, 0x20 italic, 0x400 bold, 0x800 bold italic (all checked against PANOSE), 0x40/0x80 for
  the Bitstream fonts (no PANOSE; read as book weight, regular/italic). 22 font names: 15 Bitstream/Corel fonts, all on
  the discs (1,114 TrueType font names there), and 7 Windows fonts (Times New Roman 1,692 entries, Arial 571, Courier
  New, Arial Narrow, Wingdings, Bookman Old Style, News Gothic MT) left to the system.
Drawing: each character's glyph outline (Java2D, from `CcxDecoder.Fonts`: `gallery.catalog.DiscFonts`, else the system
font of that name, else serif/sans-serif/monospaced by name) at its origin, turned by the angle, mapped by the group's
matrix; one non-zero shape per run (glyph contours overlap; every writer fills non-zero shapes non-zero), quadratic
curves raised to cubics, through `Sink.shape` (full precision: glyphs need more than whole CMX units; CompactDrawing
keeps the shape as a one-item VectorDrawing). Against Corel's previews (300 text files): 17.33 -> 15.48, 279 better,
2 slightly worse (FTHR_DAY: the Mac-Roman apostrophe, since fixed; 1mbuoyrs: preview noise). Decoding Spain9 (a map) takes 4 ms.
Exports carry the text as outlines (not editable as text; no fonts needed); 5 files rendered by Inkscape and
Ghostscript match the app. DiscFonts' index (fonts.ser, ~90 KB) takes ~3 s to build once.

## Lenses (added 2026-12-02)
58 PolyCurves in 30 files (attribute 0x04, mostly car windows and flag maps). libcdr's readLens: u8 type (1 glass, 2
magnify, 3 fisheye, 4 wireframe); glass: u8 tint method, u16 rate (0.1 %), u16 colour, u16 range procedure. All 58 are
glass with the lens colour equal to the shape's solid fill; tint method 0 (54) or 1 (4 flag maps). Drawn as the fill
made partly transparent (`Fill.opacity`, solid fills only). The rate is the opacity, as libcdr reads it: Okyou's rate
1000 matches Corel's preview as fully opaque (18.0) and not as invisible (41.9); greecef and macedonf (tint 1) also fit
opacity better. All 30 files: 12.4 (shapes skipped) -> 11.4. Exports: SVG fill-opacity; PDF/AI ExtGState /ca; EPS and
WMF have no transparency: the colour is mixed toward white by the opacity (right over white).

## PowerClip containers (added 2026-12-02)
157 containers in 56 files (attribute mask 0x10; no canvas 0x08 on the discs). After the fill and outline specs: u16
procedure id, u8 (always 1). 'ixpc'[id] is the 'proc' that follows the record behind a JumpAbsolute (157 of 157): the
contents. libcdr does not read containers (it drops the object). Drawn as: the container's fill, then the contents
(decoded like the drawing, bitmaps included, and claimed so they are not drawn in place) clipped to the container's
outline (even-odd), then its outline (or the outline first when it is drawn behind). Model: `VectorDrawing.Clip`
(path + contents) as an `Item`; `CompactDrawing` keeps it in a fill slot. Against Corel's previews (56 files, whole
image): 48.2 -> 20.7, all 56 better. Exports: SVG `<clipPath>`; PDF `W* n`; EPS `eoclip` (contents with full support:
gradients, pictures, patterns, nested clips); WMF has no clip paths, so each shape inside is intersected with the clip
(`Area`), outlines as the area they cover (`createStrokedShape`), gradient bands too; pictures inside are not clipped in
WMF. Checked: thumbnails pixel-identical; 8 files rendered by Inkscape (SVG, WMF) and Ghostscript (PDF, EPS) match the
app (errors 0.5-4).

## Pattern and texture fills (added 2026-12-02)
47 shapes in 38 files. Fill record (libcdr's readFill, 16-bit): u16 tile id, u16 width, u16 height (1/1000 inch = drawing
units), u16 x/y offset (% of a tile), u16 row/column offset %, u16 flags; then type 7/8 (two-colour bitmap): u16
foreground, background colour, u16 screen; 9/10/11: a box (4 s16: the tile's region of vector art); 11 (texture) also
u8, u32 resolution, u16 maximum edge, 3 strings (u16 length), u16 n, n x 8 bytes. Tiles are found through the index
tables in the LIST 'indx' after the page (offsets counted from the 'pack' header, as JumpAbsolute): 7/8 -> 'ixtl' type 5
-> LIST 'imag' with a 1-bit BMP (clear bits foreground, set bits background, as libcdr); 10 -> 'ixpc' -> the 'proc'
right after the shape (vector tile art, cut to the box); 9/11 -> 'ixef' -> LIST 'imag' with an RI bitmap inside the
'proc' after the shape. All 46 resolve. Those procs are claimed by their fills and not drawn in place (`Ctx.claimed`);
bitmaps inside a vector tile are part of it. Texture fills store a 0 x 0 tile: one tile stretched over the shape. RI
24-bit pixels are B, G, R (textures' colours confirm it). Tiles start at the shape's bottom-left corner (libcdr); the
flags and row/column offset are ignored (no 'relative' flag 4 on the discs, offsets all 0). Score against Corel's
previews (38 files, whole image): 70.3 before (tiles drawn in place, filled shapes skipped) -> 21.3; 34 better, none
worse. Viewer: `PatternPaint` (TexturePaint; vector tiles drawn at the shown resolution). Exports: SVG `<pattern>`
(PNG data or the tile's own elements); PDF/AI tiling patterns (images as XObjects; inside vector tiles gradients and
nested patterns are flat); EPS: the tile as a procedure (image data as arrays of 30 KB hex strings), drawn once per cell,
each clipped to its cell, inside the shape's clip; WMF: the tile's average colour. Checked: thumbnails pixel-identical;
8 files rendered by Inkscape (SVG) and Ghostscript (PDF, EPS) match the app. Inkscape's PDF import draws tiling
patterns at the wrong scale; Ghostscript draws them correctly.

## Embedded bitmaps (-69 DrawImage, added 2026-12-02)
143 records in 139 files (129 1-bit, 11 24-bit RGB, 3 8-bit palette). Layout from libcdr (readDrawImage, readRImage):
rendering attributes (fill, outline), box and crop box (4 s16 each, y up), matrix (u16 type; if > 1 six LE doubles
a b c d tx ty, x' = a x + c y + tx), u16 image type, u16 image index. The image is the LIST 'imag' ('info', 'data')
right after the record, behind a JumpAbsolute; 'data' is an RI image: u32 colour model, 4, u32 width, u32 height, 4, u32
bpp, 4, u32 pixel bytes, 32, [palette if < 24 bpp and model not 5/6: 2, u16 n, n x BGR], rows bottom-up (stride =
bytes / height). 1-bit (model 6): set bits = fill colour (transparent without), clear bits = outline colour (black
without), as libcdr's _monoImage. Rules found against Corel's previews (`ImgScore`-style whole-image error, 139 files):
- Size: the box is the image's size cut down to whole units at exactly 254 pixels a unit: floor(px / 254) reproduces
  all 131 coarse boxes (250 or 256 miss some; rounding matches only a third). The decoder uses px / 254 whenever it
  agrees with the box, else the box (12 fine boxes, e.g. FAITH/nat_2). Error: no images 42.0, libcdr's stretch to the
  box 36.4, px/254 18.4. Exception: SPORTS/Golf/RCIS0293, whose page is exactly the 5 x 5 box: the image comes out ~10%
  too large and cropped (worse than no image: 25.2 vs 19.9).
- Only images in the main record stream are pictures: all 10 inside 'proc' chunks are texture tiles (water, wood,
  parchment, sandpaper, pebbles) for texture fills, and drawn as pictures they covered the drawing. With that: 17.1.
Model: `VectorDrawing.Picture` (image + pixel-to-drawing transform), an `Item` with a picture; `CompactDrawing` keeps
it in a shape's fill slot. Exports, all lossless: SVG `<image>` with PNG data; PDF image XObject (Flate, SMask when any
pixel is transparent); EPS imagemask per colour for 1-bit, RGB `image` otherwise (hex); WMF STRETCHDIB (1-bit DIB for
1-bit images; upright rectangle only, no transparency, neither of which occurs). Checked: thumbnails pixel-identical on
all 139 files; exports of 6 files rendered by Inkscape (SVG, PDF, WMF) and Ghostscript (EPS) match the app's render.

## Fountain fills (fixed 2026-12-02)
Header (18 B), as libcdr (LibreOffice's Corel importer, CMXParser::readFill) reads it: u16 type (0 linear, 1 radial,
2 conical, 3 square), u16 screen, u16 edge pad %, s16 angle (0.1 deg), 2 bytes, s16 centre x %, s16 centre y % (share of
the box, y up), u16 steps, u16 blend mode (0 two-colour, 3 custom; no rainbow seen). The old decoder took the screen word
as the type (folding in the pad), so radial fills with a pad and all conical fills were drawn linear, and pad and centre
were ignored. Geometry (`VectorDrawing.linearAxis/radialCircle/centre/conicalPos`): pad trims both ends of linear and
radial blends; radial = circle at the offset centre reaching the box's farthest corner, times (1 - 2 pad); conical = last
colour along the angle, first opposite, symmetric both sides, no pad; square (type 3, 30 files; the old misreading hid them, added 2026-12-02) = concentric squares turned by the fill's angle: blend position 1 - max(|u|, |v|) / r in the turned frame, r the smallest square reaching the box's corners, times (1 - 2 pad) (`squarePos`, `squareRadius`); against the previews 11.67 vs 11.76 with the radial radius and 11.72 drawn radial (FRAME095/096 and WEDNG007 decide it; modest evidence). Viewer: `PositionPaint` (shared with conical); exports: bands of nested squares, like conical's wedges (`VectorDrawing.bandRegion`). A few two-colour
fills store both stop positions as 0: treated as 0..100.
How it was checked: no Corel exports exist on the discs, and Inkscape's libcdr would not open CCX, so each file's own DISP
preview (Corel's 96x96 render) was the reference, scored on gradient pixels only (3x3 blur against dithering) and only for
files whose preview matches us elsewhere (many previews are broken: palette shifts, objects drawn solid navy). Results:
radial 46.1 -> 36.6, padded fills 30.5 -> 28.3, all gradient files 30.1 -> 29.2 (mean abs error, 0-255). Conical (61
files): mirrored 22.0 vs as-linear 22.9 vs other sweeps 23.2-23.6 — the weakest evidence. Viewer: `ConicalPaint` (per
pixel, 1,024-entry colour table). Exports: conical has no equivalent in SVG/PDF/EPS, so it is written as wedges (one per
8-bit colour step, each over the last, clipped to the shape); WMF the same. Linear/radial stay true gradients.

## Groups (2026-12-04)
-13 BeginGroup / -14 EndGroup (in 2,087 of 3,000 files, ~4 groups each, nested) were ignored; now `CcxDecoder` records
them, and each text object (-72..-73), as `VectorDrawing.Group` item ranges (`groupsOpening`/`groupsClosing` per
item; PowerClip contents and pattern art keep their own).  Drawing ignores them.  SVG: `<g>`.  PDF/AI: a form
XObject per group (q/Q is not a group to importers: Inkscape makes groups of forms and marked content, not of q/Q),
sharing the page's resources (one dictionary object); a tiling pattern used inside a form maps from drawing units,
not the page (7 of 200 pattern files were misplaced before that).  Check: 200 grouped files with clips, gradients,
patterns, pictures, rendered by macOS (sips) with and without groups: 199 identical, TURTLE 6 px (pattern phase
rounding).  regressionCheck: only SVG and PDF of grouped files change; ungrouped PDFs are byte-identical.  EPS and
WMF have no groups.

## .WI photos — Java port of swi32.dll (the DLL in X86Vm as fallback)
Decoder: `WiNative`, a port of `Gallery/Programs/swi32.dll` (disc 1) for the one parameter set every photo on the discs
uses (census of all 60,195: "WI" v4, 3 channels, depth 8, [134]=2, coder [108]=2 / [104]=1, no unary counts; 384x256
or 256x384). ~5 ms per photo against ~405 ms emulated; `./gradlew wiCheckAll` (2026-12-03): all 60,195 photos pixel-identical
to the DLL, 0 declined, 29 min on 14 threads (nearly all of it the emulator). Ported from the disassembly and a Ghidra decompile, each stage
checked against the DLL's own function run in `X86Vm` on the same input; `./gradlew wiCheckAll` compares whole photos.
Anything else (other parameters, or anything the port throws on) goes to the DLL through `X86Vm` (~700 lines, 41
integer mnemonics, KERNEL32 stubs); the DLL is read only then (`Catalog.wiCodec()`: -Dgallery.swi32,
~/.corelgallery/swi32.dll, else scan sources); NOT bundled.
Format (all bit fields MSB first):
- Header: "WI", u8 version, u16 height, u16 width, u5 depth, bit 3 channels, bit ? u8 : u16 quantiser Q, u2, u2 [108]
  (significance coder), u2 [104] (value coder), three unary counts, bit; v3+: bit, if 0 a 3-byte colour; v4+: u8; two
  optional blocks (bit, u16 n, n bytes); byte align.
- Levels L = floor(log2(min(h, w) - 2)) - 2 (5). Level l covers Hn = (h + 2^(l+1) - 2) >> l rows (Wn likewise);
  its low half Hh = (Hn + 2) >> 1. Bands: 0 rows [0,Hh) cols [Wh,Wn); 1 rows [Hh,Hn) cols [0,Wh); 2 both high.
- Low band per channel (luma, two colour differences): u5 n, u(n) offset, then each value v = u(n) - offset,
  stored as (2v ± 1)·32Q, 0 as 32Q for luma; then converted to RGB (R = Y + U + 5V/8, G = Y - 5V/8 - U/4,
  B = Y + 7V/4 - U, C division).
- Each finer level: every plane expanded by bilinear prediction (DLL's rounding); bit, or bits 0 1 = luma only, 0 0 =
  nothing. Per channel a fresh adaptive Huffman (FGK, 256 symbols + escape with 8 raw bits; 255+ chains a further
  value), per band a bit then a quadtree over the band: 15 codes say which quadrants follow (in a fixed order), leaves
  of 2x2 with a 4-bit mask code, else one bit per coefficient (the last implied). Each coefficient: sign bit, value
  (v + 1)·Q + Q/2, added as the wavelet's stencil (low 1 2 1, high -1 -2 6 -2 -1, x2 for bands 0 and 1; taps over
  the edges dropped, with the DLL's quirks at even sizes) to all three planes in the channel's colour mix
  (luma 1,1,1; U 2, -1/2, -2; V 5/4, -5/4, 7/2).
- Bytes: (v + 16) >> 5 clamped to 0..255; output RGB top-down.

## Colour models
'rclr': u16 n, then per colour u8 model, u8 palette, values. Models on the discs (20,000-file census): 5 RGB (3 bytes,
13,171 files), 2 CMYK percent (4 bytes, 6,540), 3 CMYK 0-255 (4 bytes, 596), 1 Pantone (u16 number, u16 tint %; 118
files, 201 numbers).
Model 6 HSB (9 colours in 7 files, mostly FOOD/MENUS backgrounds): u16 hue (degrees), u8 saturation, u8 brightness,
converted as libcdr does; they were read as CMYK (nearly black). Those 7 files: 59.7 -> 9.9 against the previews.
Model 3 scale (fixed 2026-12-03): the decoder used to pick percent or 0-255 per colour by its values, so a model-3
colour with every value at most 100 was read as percent: 10,857 colours in 2,641 files (e.g. 0/0/0/60 as 60% black,
not 24%). Model 3 is now 0-255 whenever any model-3 value in the file is over 100; in 300 such files 233 match the
previews better, 35 worse (broken previews: navy silhouettes), 17.65 -> 15.27. A file with no model-3 value over 100
is read as percent (Tako: its black outlines would otherwise be 39% grey; its preview is broken).
CMYK looks (View > CMYK Colours, saved; thumbnails, preview, Quick Look, copy and exports follow it):
- Gallery viewer (default): R = 255*(1−C−K), as the viewer's own exports (COMPU05.BMP: 100/25/0/0 -> 0,191,255).
- CorelDRAW: as its previews show CMYK relative to RGB. CorelDRAW drew them soft-proofed (the viewer's profiles.ccm
  names "Kodak SWOP Proofer CMYK - Coated Stock" on a gamma 2.2 monitor), so even RGB colours are altered in the
  previews (pure red -> 222,47,43; black -> 23,23,23). `ColourSamples` measured 1,227 CMYK and 7,360 RGB colours over
  8,000 files; `CmykTable` fits RGB->preview (5^3 grid) and CMYK->preview (4^4 grid with nodes at 0, .15, .5, 1: light
  tints drop fast) and stores, on a 9^4 grid, the CMYK preview colour mapped back through the RGB tone curve per
  channel (a full 3-D inverse amplified noise near black and turned 100% black brown). Held-out CMYK error 12.8 vs
  32.2 for the viewer's formula; real profiles do worse (Apple Generic CMYK 13.9, Adobe SWOP 19.6, GRACoL 19.9).
  Results: 100C -> 0,145,234; 100C 100M -> 37,0,112; 100M 100Y -> 229,37,3; 100K -> 18,10,5 (SWOP's black is warm). libcdr converts Pantone through an RGB table indexed by the number, but its entries sit at
unrelated numbers for this clipart (no shift fits: median error 66 of 255, while most measured colours have a near
twin elsewhere in its table), and the discs carry only the Hexachrome palette (`Gallery/Programs/pantone.hex`, Lab +
6 inks, numbered differently again). So `pantone.tsv` holds colours measured from Corel's own previews by the
`PantoneTable` tool: 148 numbers (80 from interior pixels, the rest from edge pixels of small shapes); a missing
number takes a listed one at most 2 away (neighbours are similar: mean difference 53 against 85 for random pairs),
else grey. What stays unmeasured is mostly hidden (about 100 fills, 80 outlines, 66 gradient stops over all files).
Against the previews (118 files): 20.6 read as CMYK -> 18.1 with libcdr's table -> 13.6 measured; by eye VOLYBALL's
pale yellow, Trad-a14's brown gong, SHIELD's dark green and 1ELF's maroon now match (libcdr's table gave green,
black, grey and green). The fit is to the same previews it is scored on, so the score is not independent evidence.

## Outlines: caps, joins, dashes, calligraphic pens, arrowheads
Layouts as libcdr reads them. 'rotl' (outlines): u16 n, then 6 u16 refs each (line style, screen, colour, arrowheads,
pen, dash). 'rott' (line styles): u8 spec (1 none, 2 solid, 4 dashed, 0x20 scales with the object), u8 caps (low
nibble: 0 butt, 1 round, 2 square) and joins (high nibble: 0 miter, 1 round, 2 bevel). 'rdot' (dashes): u16 n, n x
u16 lengths in line widths, dash and gap alternately. 'rpen': u16 width, u16 aspect (%), s16 angle (0.1 degree), 2
bytes, matrix (u16 type; if > 1, six LE doubles). 'rota': u16 n, n x (u16 start arrow, u16 end arrow) into 'rarw':
u16 n, n x (s16 x, s16 y), n node types, u16 pullback; the tip at the origin pointing along +x, y up.
Model: `VectorDrawing.Pen(rgb, width, behind, cap, join, dash, nib)`. The nib is the pen's matrix turned by its angle
and squashed by its aspect; when its two scales agree (almost every pen) it reduces to a width (x sqrt|det|),
otherwise the pen is calligraphic and strokes in nib space (the stroked outline of a round pen, mapped by the nib).
Miter limit: 5.5 degrees (1/sin 2.75 = 20.8), from the Gallery viewer's WMF exports (the previews could not tell: 5 to
45 degrees scored within 0.01). On the full canvas SYMBL92 and RecycleA score worse below a ratio of 15, COLOPHN3's
face worse below 19, and COLOPHN3's mouth corner (ratio 22.5) is bevelled by the viewer, while 5 degrees (22.9) drew
it as a long spike; FAWN and C1B barely care. So Corel's limit lies between ratios 19 and 22.4. Outlines wider
than the shape they outline (the box around its points, more than two points, neither side 0) get round corners
instead of mitred ones: on BORD10_ 74-unit outlines around 30-unit squiggles mitred every sharp turn inside tiny curve
segments into long spikes. Corel's viewer and CorelDRAW draw those spikes too (its export and the file's preview show
them), each differently, but no artist meant them. In the 300-file regression sample this changed the render of 2 files
and the exports of 8. Lines
thinner than the smallest visible width are drawn with round ends and corners, as Corel's (and Windows') one-pixel
pens draw them: with butt ends these scored worse against the previews (changed files 12.99 -> 12.93).
Arrowheads (checked against WMF exports from the original Corel Gallery viewer in `reference/corel-wmf`, see reference/README.md): closed
parts filled, open parts stroked; scale as libcdr: 1000 arrow units = 2 x line width, the width at least 0.028 inch
(matches Corel to the unit in BPX, MASK01 and MASK01's scaled pen). Placement: CorelDRAW shortens the line by sliding
each arrowed end node back along its direction by the pullback, the tip at the old node; when an end has not that
much room (its neighbouring point, a control point for a curve, is nearer than the pullback; or a single segment's two
pullbacks overlap), the line is kept whole and the arrows are pushed out by the pullback instead. That rule matches
all 6 arrowed lines in BPX, MASK01 and PUPPETS (3 shortened, 3 pushed out), and SKELETN2's 11 dots land exactly; pulling back by a fraction of the room,
as first written, put BPX's arc arrows ~90 units short of their ends and MASK01's 400 units out.
Against Corel's previews (1,500 files): 13.606 -> 13.607 (14 better, 22 worse by small amounts, the rest equal).
Thumbnails pixel-identical (1,500 files). Exports: SVG stroke-linecap/linejoin/miterlimit/dasharray; PDF/AI J/j/M/d;
EPS setlinecap/setlinejoin/setmiterlimit/setdash; calligraphic outlines as filled shapes in every format; WMF as above.
8 files (calligraphic, dashed, square-capped, arrows) rendered by Inkscape (SVG, WMF) and Ghostscript (PDF, EPS) match
the app.

## Checked against the Gallery viewer's exports (2026-12-03)
16 files exported as WMF by the original Gallery viewer (reference/README.md), rendered by Inkscape and compared with
ours on the same canvas (the WMF canvas is the drawing's bounds). The viewer writes every outline as a hairline, so
outline widths cannot be judged from these; fills and geometry can. Mean error 0.5 to 4.5 of 255 for most files.
- Fountain blend mode (u16 at header + 16, before the stops): 0 two-colour, 1 and 2 rainbow, 3 custom. A two-colour
  blend may still carry the stops of an earlier custom one (126 fills in 15 files): only its first and last colours
  count (CELPHON2's buttons and screen: 12.5 -> 3.4 against the viewer; the 10 such files against the previews
  15.7 -> 12.2). Rainbow blends (21 fills, COLOPHN3 and hahanohi) turn the hue round the colour wheel: mode 1
  downwards, mode 2 upwards (COLOPHN3's red to yellow runs through magenta, blue, cyan and green in its preview and
  in the viewer's export).
- Fill box: fountain fills are laid out in the bounding box stored after each PolyCurve's node types, not the
  points' bounds. They agree within 1% for 87% of gradient shapes; they differ for shapes split off a larger one
  (COLOPHN3's letters keep the whole line's box, and each also ends with a stray move to the text origin, which the
  decoder now drops: a move is passed on only when a segment follows, 69 files have such letters) and
  because the points include control points. COLOPHN3 15.6 -> 6.6 against the viewer, CANDL002 2.37 -> 1.78; small
  gains in every gradient category against the previews (e.g. linear+radial 21.96 -> 21.82). `Fill.box`.
- Conical fills: confirmed (EU_VAN4's hubcaps match the viewer within 1-3 levels round the circle; ALBATRST,
  BACHWARB under 1).
- Square fills: confirmed at 90 degrees, which nearly all are (TABLE002, DRAGSTER best at the current size).
  Rotated squares: ACTIV006 (225 degrees, centres far outside the spring coils) matches best at the current size
  (spring region 5.98; 0.8x 8.24, 1.2x 7.14), but season1 (55 degrees, centred) matches best about 1.33 times
  larger. No simple rule fits both (half-diagonal, circumscribed circle, the turned box's diagonal, unrotated box
  times |cos|+|sin| all tried); only season and season1 are affected, so the rule stays.
- COLOPHN3's doubled text is in the file: two text objects (black shadow and rainbow) in AvantGarde Bk BT, CorelDRAW
  6/7's default font, plus a curve copy of the rainbow text in a handwritten font, with the same vertical extent
  and centre (the converted letters each keep the paragraph's box and end with a stray move to its origin).
  Probably the text's own font was missing when the file was made, the text fell back to the default, and a
  converted copy kept the look without the live text being deleted. Scanning all 152,731 files: 1,954 have live
  text, 69 have curves converted from text, and COLOPHN3 is the only one where the two overlap.
- TXTR-024 and LOGO_S, the worst against their previews among gradient files, match the viewer (2.7, 2.5): their
  preview differences are CorelDRAW's look, not the decoder.

## Keywords from the pictures (2026-12-03)
`Catalog.KeywordSource`: file name, file path, Corel keywords, text, colour, style, visual; the Search In button picks
them (saved in Preferences).  Scores: Corel 6/4, name 3, text 3, colour/style/visual 2, folders 1.
- Text: `CcxDecoder.decode(d, text)` collects each text object's characters with their places in CMX units and writes
  them in reading order (lines by baseline, left to right, a space at gaps over 1.5 em), because runs are stored by
  style, not position: a map's small capitals are one run and the lower case another ("SI" + "an gnacio").  Per text
  object, so a shadow copy does not interleave (COLOPHN3).  1,950 files have text.
- Colour: a 64 px render, pixels named by hue, saturation and brightness (12 names, grey also as gray); a colour
  counts at 7% of the drawn pixels, white at 25%.
- Style: black and white, line art (mono, under 35% ink), silhouette, colourful (5+ colours), gradient, pattern,
  bitmap, text/lettering, simple (<= 15 shapes), detailed (>= 600), border/frame (empty centre), wide/banner, tall.
- Text, colour and style for all 152,822 drawings take about 11 s on 14 threads (`PictureKeywords.fromDrawings`),
  cached in pictures.ser with the duplicate signature and a fingerprint of the drawing code (`Catalog.drawingCode`:
  CRC of the class files of gallery.codec, gallery.drawing, PictureKeywords and DiscFonts), so any change to decoding
  or rendering redoes it at the next start, with no version number to bump.  The same pass keeps a fingerprint of each
  drawing's 64 px render.
- Visual: three paths (`gallery.vision.VisualModel`), the best the hardware allows picked at runtime
  (`VisualModel.best`, overridden by -Dgallery.visualModel=NEURAL_ENGINE|GPU|CPU), each downloading its own files
  into its own folder at first use, a path that fails to start giving way to the next (`Catalog.openVisualModel`):
  - NEURAL_ENGINE: Apple's MobileCLIP-S0 (Core ML packages from apple/coreml-mobileclip) through
    src/main/swift/mobileclip-helper.swift, which Gradle builds with swiftc on macOS into the jar (`MobileClip`
    copies it out and runs three over stdin/stdout: the picture model on the Neural Engine and again on the GPU,
    each batch to whichever is free (`Embedder.imageParallelism`), and the text model); Apple silicon only.  Weights: Apple Machine
    Learning Research Model License (non-commercial research; the model card's link to a sample-code licence is
    dead).  Pictures 256 px BGRA, tokens padded with 0.  Each request is handled in its own autorelease pool:
    without one, every pixel buffer and result was kept (13 GB after two minutes of scanning, and the helper
    slowed to a crawl, the render threads idle).  Results are read in place, not as NSNumbers: ~1,100 pictures a
    second, memory flat at ~200 MB over 20,000.
  - GPU: CLIP ViT-B/32's picture model in half precision (Xenova's vision_model_fp16.onnx) on ONNX Runtime's WebGPU
    provider, the quantized text model on the CPU beside it.  float16 input converted by `Clip.half` (Java 17 has no
    Float.floatToFloat16; identical on a million values).
  - CPU: CLIP ViT-B/32 quantized (Xenova, MIT), both models on the performance cores, vocabulary first.
  All share `Tokenizer` (CLIP's BPE, vocab.json and merges.txt).  `Embedder.textAlongside`: where the text model
  runs on other hardware than the picture model, the vocabulary is embedded while the first pictures are.
  Measured through the real scan (M4 Pro; 640 drawings, app's labelling rule, share with a label among their own
  Corel keywords; steady drawings a second): MobileCLIP-S0 on the Neural Engine 62.5% (18.2% of labels), ~1,300
  (40,000 drawings; ~800 until scoring was the limit: one thread summing in double; `PictureKeywords.dot` sums in
  eight floats, 800 -> 1,264, and scoring on a quarter of the cores 1,294; then the GPU helper beside the Neural
  Engine one 1,033 -> 1,320, which gained nothing while scoring was the limit);
  CLIP on the GPU 53.3% (12.8%), ~330; CLIP on the CPU 49.8-50.9% (12%), ~250.  The model alone: MobileCLIP-S0
  1,650 pictures a second on the Neural Engine, S2 630 (70.2% top 6), B 257; CLIP fp16 401 on the GPU.  More render
  threads than half the cores gain nothing on any path.  Pictures drawn on white.  Vocabulary: Corel's keywords given to 10+ files; each word is
  the mean of five prompts ("a clipart illustration of / a drawing of / a cartoon of / an icon of / a picture of
  <word>", `PictureKeywords.PROMPTS`); per picture up to 12 words within 0.05 of the best and above 0.2, one of
  each plural pair (2026-12-04, method 3: was up to 6 within 0.03; 2,000 of each, MobileCLIP-S0: drawings 4.41 -> 9.48
  words on average, photos 3.69 -> 6.38, the library 4.2 -> 8.6; the added words are weaker matches).  Tested on 640 drawings against their own Corel keywords (share with at least one label among
  them): 3+ files and one prompt 47.0%, five prompts 48.6%, 10+ files 50.3%, both 51.9%; subtracting each word's mean
  score (so words that score high on everything stop winning) was worse, 42.0%.  `VISUAL_METHOD` is part of
  visual.ser's signature: changing how labels are made drops the cache and the scan redoes everything.
  Speed (M4 Pro, 10 performance + 4 efficiency cores), drawings, step by step (2,000 drawings): 135 a second;
  pixels converted on the render threads ~135 (no gain); scoring sorts only words within the margin of the best
  ~144; scoring beside the model's next batch ~149; the model on the performance cores only (`Clip.threads`,
  sysctl hw.perflevel0.physicalcpu; its threads wait for each other, so one on an efficiency core holds the rest
  back; ONNX Runtime's busy-waiting off was slower) ~230.  With one render thread the labels are identical to before
  these steps.  Labels are not repeatable run to run (34% identical sets, 84% the same top label): the quantized
  model scales each batch as a whole, and which drawings share a batch depends on the render threads.
  Earlier figures: drawings about 135 a second, .wi photos about 24 (the x86 emulator: its stub lookup ran
  a HashMap on every instruction, now only in the stub range: 19 -> 24, pixel-identical), so the whole library took
  about an hour.  Since photos decode in Java (~5 ms), the model sets the pace: MobileCLIP-S0 on the Neural Engine +
  GPU, 3,000 of each (2026-12-03): drawings 332 a second, photos 334, so the whole library about 11 minutes; the vocabulary takes about 15 s.  CLIP alone does 209 pictures a second on the CPU (quantized
  model).  Core ML (the Neural Engine and GPU) does not help: ONNX Runtime hands it only 79-204 of the model's 1,101
  operations in some 50 pieces, so it ran at 46-169 a second; the full-precision export (350 MB) 124-159, half
  precision 46-81.  More render threads than half the cores gain nothing.  Saved
  every 2,000 pictures to visual.ser, so a stopped scan resumes.  visual.ser keeps the render fingerprints its
  keywords were made from; at start, pictures whose render has changed since lose their visual keywords and the next
  scan redoes just those.  The scan starts by itself after the text/colour/style pass (downloading the model the first
  time); Catalog > Pause Visual Keywords stops it until resumed (pref "visualPaused", kept across restarts).  Catalog >
  Reset Visual Keywords… deletes visual.ser and rescans from nothing (stopping a running scan first).  Files written before fingerprints existed are kept as they are.  Checked by eye on the first 2,700: penguins,
  butterflies, clouds, flowers, frames and quilt patterns named correctly.

## Not done / ideas
- Visual keywords for objects within drawings (tried 2026-12-04, not adopted). 640 drawings with Corel keywords in the
  vocabulary, scored against them (hit = a label among them), two samples; whole drawing (current): hit 69.1 / 73.8%,
  precision 17.5 / 18.4%, recall 24.1 / 26.9%.  CorelDRAW's groups as objects (3-60% of the drawing, outermost, largest
  4): only 13% of drawings have one, mostly parts (shading, outlines, frames) adding shape words; hit 70.0%, recall
  24.5%.  Overlapping crops (4 corners at 60% + centre), each crop's top 3 words within 0.03 of its best, kept when
  within 0.10 of the whole's best: hit 72.3 / 77.2%, precision 14.5 / 15.1%, recall 25.9 / 29.1%, but 6 model runs per
  drawing (~45 min for the drawings) and much of what it adds is wrong (eel, stingray for a jaw; bicep for an ostrich).
  Words in 2+ crops: hit 70.2 / 75.2%, precision 16.2 / 17.2%; mean of whole and crops, or max: no better than whole.
  The model's 256 px input is the limit; a model taking larger pictures would be the next thing to try.
- Text: done (see the Text section). Clipping would be 88-90
  (AddClippingRegion, RemoveLastClippingRegion, ClearClipping): none in all 152,822 files. Also ignored, harmlessly: -17
  BeginProcedure / -18 EndSection (proc markers); -22/-23 Begin/EndEmbedded (13 files) only ever wrap the art inside a
  full-colour pattern's tile proc (payload always 01 00 00 00 00 00 00 00; 303 shapes, 18 groups, 1 bitmap), which is
  drawn as the tile; PostScript fills (fill type 6, 1 shape, COMPU05's /CircleGrid with 12 12 12 40 40: outline only).
  The Gallery viewer's WMF export of COMPU05 leaves that shape out entirely; it lies on a black column, so ours (a black
  outline on black) looks the same, and the viewer's bitmap export shows that column plain black too. The viewer
  probably cannot draw PostScript fills at all, so what CorelDRAW would print is still unknown. See the feature table for examples of each. .cdr/.wmf/.emf input.
- PostScript fill seen in a preview: COMPU05's preview shows the /CircleGrid column as black with a fine dot grid,
  so CorelDRAW drew it; 96 px is too coarse to reproduce it from.
- Uncompressed CMX with 32-bit coordinates (RIFF 'CMX1', as the Gallery viewer re-exports): not read; none on the discs.
- Untested: portrait/odd-width WI.
- Possible follow-ups: multi-select copy/export; copy as SVG text; more duplicate recall for differently named files;
  per-folder "hide duplicates" explanation in UI.
- Thumbnails: the window has no overall memory cap (81 pages of art, doubled from 41 on 2026-12-02 after the art
  shrank to ~half: about the same memory as before, ~45 MB at 128 px, ~180 MB at 64 px). Not tried: a real Retina screen, fractional scales (1.25/1.5).

