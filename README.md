 <img src="src/main/resources/gallery/ui/icon.png" width="256" height="256" alt="">

# Corel Gallery

A cross-platform replacement for the browser that came with Corel Gallery 1,000,000 for Windows 95. An unofficial fan project, not affiliated with or endorsed by Corel.

Vibe coded with Claude.

![Corel Gallery searching for "test"](docs/screenshot.png)

Discs can be downloaded from https://archive.org/details/corel_gallery_1000000_win95.

Java 17+ / Swing. One dependency, ONNX Runtime (MIT), for the optional visual keywords; it is packed into the jar with its native libraries for Windows x64, Linux x64/ARM and Apple Silicon Macs (not Intel Macs).

    ./gradlew build
    java -jar build/libs/CorelGallery.jar

(or `./gradlew run`). The Gradle wrapper downloads Gradle itself on first use; only a JDK 17+ is needed.

    ./gradlew dist

builds double-clickable apps into `build/dist`, with the app icon made from `src/main/resources/gallery/ui/icon.png`: `macos/Corel Gallery.app` (with its own Java runtime, so nothing else to install; built on macOS only, and not signed, so other Macs need right-click > Open the first time) and `windows/CorelGallery.exe` (the jar wrapped by Launch4j; it needs Java 17+ installed on the Windows machine and offers the download if it is missing). `./gradlew macApp` or `./gradlew windowsExe` builds just one.

GitHub Actions builds both (and the jar) on every push and pull request; pushing a tag such as `v2.1` also publishes them as a GitHub release, with the annotated tag's message as the release notes (`git tag -a v2.1 --cleanup=verbatim -F notes.md`; `--cleanup=verbatim` keeps Markdown headings). The tag sets the version the release carries (`v2.2` builds 2.2); `version` in `build.gradle.kts` is only the default for local builds.

**Updates:** a built copy (the Mac app, the .exe or the jar) checks GitHub for a newer release once a day at startup (**Help > Check for Updates at Startup** turns this off; **Help > Check for Updates…** checks now). It shows the release notes and offers **Install and Restart**, which downloads the file for that kind of copy, checks it against the SHA-256 digest GitHub lists for it, puts it in place of the running copy and opens the new version, or **Skip This Version**. When the copy's folder is not writable (for example the .exe in Program Files), it opens the release page instead. A copy run from the build classes (`./gradlew run`, an IDE) has no version and never checks by itself.

1. Choose **Catalog > Add Discs…** and pick the folder with GALLERY1M01–14.iso (scans take a minute per disc; results are cached in ~/.corelgallery).
2. Type keywords. Corel's own keyword database (disc 1) is used, plus file and folder names: whole or the start of a name (`busin279`, `busin279.ccx`, `nasi13`, `housfurn`), and a term with a `/` matches anywhere in the path (`business/busin`). Terms are ANDed; `-word` excludes; `ext:ccx` filters by type.
   **Search in** (top bar) picks which kinds of keyword a term may match: file name, file path (folders), Corel keywords, text in drawings (map labels, card greetings: `belize`, `anniversary`) and visual keywords. Colours (`purple`, `turquoise`) and style (`line art`, `silhouette`, `border`, `gradient`, `simple`, `detailed`…) are always searched, since a search for one of those words means it. The text, colours and style are read from every drawing in the background after the duplicate check (about 15 s; cached in `~/.corelgallery/pictures.ser`, and worked out again whenever the app's drawing code changes). Visual keywords are worked out in the background from startup, after the text, colours and style: the first time, the app downloads an image model from Hugging Face (never bundled), then finds the Corel keywords that best describe each picture, drawings and photos alike, with a progress bar in the status bar. It picks the fastest model this computer can run:
   - **Apple silicon Mac:** Apple's MobileCLIP-S0 on the Neural Engine (about 116 MB, `~/.corelgallery/mobileclip-s0`), through a small Swift helper the build compiles on macOS. The best labels by some way, and about 1,300 drawings a second: the picture model runs on the Neural Engine and the GPU at once. Its weights are under Apple's Machine Learning Research Model License (non-commercial research use).
   - **A GPU that ONNX Runtime can use (WebGPU):** OpenAI's CLIP ViT-B/32 in half precision on the GPU (about 243 MB, `~/.corelgallery/clip-vit-b32-fp16`), about 330 drawings a second.
   - **Otherwise:** CLIP ViT-B/32 quantized on the processor (about 155 MB, `~/.corelgallery/clip`), about 250 drawings a second.

   A path that fails to start gives way to the next. Labels from different models differ, so changing model rescans. The whole library takes about ten minutes on the Neural Engine (about 330 pictures a second, drawings and photos alike). **Catalog > Pause Visual Keywords** stops it, and it stays paused across restarts until **Resume Visual Keywords**; it carries on from where it stopped. **Catalog > Reset Visual Keywords…** forgets them all and starts the scan again from the beginning. When a change to the app draws a picture differently, that picture's visual keywords are dropped at the next start and the scan redoes only those. The details panel lists each kind of keyword an item has.
3. Select a thumbnail, pick SVG / PDF / EPS / Adobe Illustrator / WMF / PNG / original, **Export…**. You can also drag a thumbnail into Finder.

Supported: .ccx/.cmx vectors (own decoder, including text and bitmaps embedded in them), BMP/PNG/JPG/TIFF, and Corel .WI photos. Not yet: .cdr/.wmf/.emf.

**Text in clipart** (about 1,700 files, mostly maps, cards and menus) is drawn with the fonts it names: the Bitstream fonts come from the TrueType files on your discs (indexed once and cached in `~/.corelgallery/fonts.ser`, never bundled), Windows fonts such as Times New Roman or Arial from your system, with a generic serif or sans-serif when neither has the font. Exports contain the text as outlines, so they need no fonts but the text is not editable as text.

**.WI photos** (a proprietary Summus wavelet format) are decoded in Java by `WiNative`, a port of the decoder in Corel's
`swi32.dll`, so the photos on the discs need nothing else: no DLL, no Windows, no native code. It takes about 5 ms per photo, and
`./gradlew wiCheckAll` checks it pixel for pixel against the DLL on every photo on the discs (all 60,195 identical).
The port covers the one set of parameters all of Corel's photos use. Only a .WI file from somewhere else that uses
other parameters falls back to the DLL itself, run by `X86Vm`, a small pure-Java 32-bit x86 interpreter (about 0.4 s
per photo). In that case the DLL is read from your own disc 1 (`Gallery/Programs/swi32.dll`, cached as
`~/.corelgallery/swi32.dll`, or point to a copy with `-Dgallery.swi32=/path/swi32.dll`); it is never bundled.

## Using it
- **Tree** (left) has two roots. **Categories**: folders merged across all discs, with counts for the current type filter. Click one to browse it; the search box narrows within it. The **Only in selected category** checkbox (top bar) controls this: checked = search just that folder and its sub-folders, unchecked = search everything. Clicking a folder turns it back on. While you type a search, the tree shows only folders that contain matches (counts are match counts) and expands them; clear the search to get the full tree back. Selecting an item in the grid expands the tree and highlights the folder it lives in (this doesn't change the search scope). **Keywords**: every Corel keyword and visual keyword of the items shown, in folders by first letter, with how many items have each. Spellings of one keyword are merged (case, trailing punctuation, possessives, plurals: "baby", "baby's" and "babies"); plurals the rules get wrong are listed in `src/main/resources/gallery/catalog/keyword-singulars.tsv`. Click one to show just those items (with the search, if any).
- **Whole words** (top bar): each search word then matches only whole words and their plurals ("man" finds man and men, not manuscript or manatee); unchecked, a word also matches the start of longer ones. Remembered across restarts.
- **Details** (under the preview): the folder, the folders of any copies, and the Corel and visual keywords are links; clicking one selects it in the tree, as clicking it there does (clearing the search first if the search has left it out of the tree).
- **Slider** (bottom right): thumbnail size.
- **Quick Look**: select an item and press space (or double-click) for a full-window preview. Arrow keys browse, space/esc closes.
- **Export**: choose a format and press Export. Only PNG asks for a size. See [Export formats](#export-formats) for what each format keeps.
- **CMYK colours:** most clipart is coloured in CMYK, which Corel showed two ways: the original Gallery viewer converted it simply (bright, saturated), CorelDRAW simulated print (more muted: 100% cyan + magenta is deep purple, not pure blue). **View > CMYK Colours** switches between them (the viewer's look is the default); thumbnails, previews, copies and exports all follow it. The CorelDRAW look is measured from the previews CorelDRAW stored in every file.
- **Long names:** Corel's `CATALOG.CFG` (folder titles) and `Longname.cfg` (file names, e.g. `Brefcse2.tif` = "Briefcase") are read when discs are scanned and cached in `~/.corelgallery/names.ser`. Long names show in the grid, Quick Look, tree and exports, and are searchable. Only disc 1 carries them (Frames, Objects); the clipart and photo folders (e.g. `Hallowee`, `China_~1`) have no longer names on the discs.
- **Duplicates:** when the same picture exists in two formats (the .tif/.bmp pairs in disc 1's Objects folders) or on several discs (a few .jpg), only one copy is listed: vector, then .wi, .tif, .png, .jpg, .bmp. Corel's keywords from either copy are kept.
- **Hide duplicates:** the same drawing often appears in several folders and on several discs (Bonus/Xtra, Misc/clipartN, NAxxxx vs named copies). On the first run the app reads the small preview bitmap (the `DISP` chunk) stored in every CCX file (about 40 s for all discs, with a progress bar in the status bar) and groups files whose previews look the same: same-named files may differ slightly (anti-aliasing, redrawn geometry), differently named files must be practically identical, recoloured copies are never merged, and differently named files in one folder (alphabet letters, calendar days, symbol sets) are never merged. From each group the copy with the smoothest geometry (most Bezier curves, then most shapes) is shown and the others are hidden. The result is cached in `~/.corelgallery/dupes.ser`. **View > Hide Duplicates (N)** turns it on and off, the status line says how many were hidden from the current results, and the details panel of a shown item lists the copies hidden behind it.
- **Copy and context menu:** select an item and press Cmd/Ctrl+C to put it on the clipboard as an image (vectors are rendered at the PNG size you last used, default 1024 px, with a transparent background; bitmaps at native size). Right-click an item for Copy Image, Copy as File (SVG/PNG/GIF, for pasting into Finder), Quick Look, Export As (any format) and Export…
- **Layout:** left column = category tree, with preview, details and export underneath; thumbnails fill the rest.
- **Web art (GIF):** the ~830,000 GIFs on discs 2-6 (buttons, arrows, bullets, backgrounds, animations under `WEBART/ANIMATED`) have their own filter, "Web art (GIF)". They are kept in a compact separate index (`~/.corelgallery/webart.ser`, ~19 MB), so the normal "All types" list stays clipart and photos only. Searching and the folder tree work as usual (search "oval yellow", or `-term` to exclude). Animated GIFs play in the preview and in Quick Look; export them with "Original file from disc" to keep the animation (PNG gives the first frame), and dragging a GIF out copies the original. A few hundred GIFs (mostly arrows on disc 2) are zero-filled in the disc images themselves and show "blank in the disc image".
- **Folder name translation:** Corel's folder names are abbreviated and inconsistent in case (`Helicopt`, `AIRCRAFT`, `Spec_occ`, `Hallowee`, or just `105000`). `src/main/resources/gallery/catalog/folder-names.tsv` (about 1,100 entries; plain text, easy to edit) maps them to readable titles (Helicopters, Aircraft, Special Occasions, Halloween, Lions). Lookup order: Corel's own `CATALOG.CFG`, then the table (full path, `parent/name`, `name`), then an automatic tidy-up (case, underscores, "Roman1" to "Roman 1"). The titles show in the tree and are searchable, so "helicopters" finds the `Helicopt` folder. Names were worked out from file names, Corel's keywords and sample images; the numeric photo folders (75) and the web-art button styles were all checked by eye. Edits take effect the next time the app starts (the search index is rebuilt at every start; no cache rebuild needed). An optional third column adds search keywords that are not shown (synonyms, singulars), e.g. `christma` → "xmas holiday".

## Export formats

Vector formats are available for vector clipart (CCX) only; photos and bitmaps can be exported as PNG or as the original file. Every export decodes the file again at full precision (thumbnails use a compact form, but exports never do).

| Format | Size written | Curves | Gradients | Limitations | Notes |
|---|---|---|---|---|---|
| **SVG** | 1024 units on the longest side | Exact Béziers | Linear and radial: exact SVG gradients. Conical and square: bands | Conical and square fills are not editable gradients (SVG has neither) | Colours are exact sRGB hex values, so they look the same in every viewer. An outline drawn behind its fill is written as two paths, which every editor understands. Dragging a vector thumbnail out of the app exports SVG. CorelDRAW's groups are kept as `<g>` groups. |
| **PDF** | 8 inches on the longest side | Exact Béziers | Linear and radial: exact PDF shadings. Conical and square: bands | Colours are untagged RGB, so colour-managed viewers (e.g. macOS Preview) may show them slightly washed out | Transform written to 10 significant digits, colours to 4 decimals (every 8-bit level survives). Files are small and compressed. CorelDRAW's groups are kept as form XObjects, PDF's own grouping (Inkscape opens them as groups). |
| **EPS** | 8 inches on the longest side | Exact Béziers | Linear and radial: PostScript Level 3 shadings. Conical and square: bands | Needs a PostScript Level 3 interpreter for gradients | Same drawing code and precision as PDF. Checked with Ghostscript. PostScript has no groups, so objects come out ungrouped. |
| **Adobe Illustrator** | 8 inches on the longest side | Exact Béziers | As PDF | Not tested in Illustrator itself | An `.ai` file has been a PDF since Illustrator 9, so this is the PDF export with an `.ai` name. Illustrator, Affinity and Inkscape open it. Groups are kept as in the PDF. |
| **WMF (lossy)** | 8 inches on the longest side | Flattened to straight segments (within ¼ unit on a 30,000-unit grid) | Flat colour bands, one per 8-bit colour step | No curves or gradients to edit: a gradient becomes dozens to hundreds of shapes. Files are larger (gradient-heavy drawings up to about 2 MB). Windows' own WMF renderer does not anti-alias | 16-bit Windows 3.x placeable metafile, for programs that read nothing newer (old Office, older Windows software). No visible difference at normal sizes. Bands overlap rather than abut, so no seams show in anti-aliasing viewers. WMF has no groups, so objects come out ungrouped. |
| **PNG** | Asks for the longest side in pixels (default 1024) | Rendered | Rendered | Raster: fixed resolution | Transparent background. Animated GIFs export their first frame. Copy (Cmd/Ctrl+C) puts the same image on the clipboard at the last size used. |
| **Original file from disc** | As on the disc | — | — | `.ccx` needs software of the era (CorelDRAW 5–7 or libcdr-based tools); `.wi` photos can only be decoded with Corel's own codec, so the original is of little use elsewhere | Byte-for-byte copy. The only way to keep a GIF's animation. |

**Groups.** About three drawings in four group their objects (four groups each on average). SVG and PDF/AI keep CorelDRAW's groups, nested as they were; each text object is also kept together as a group, since its letters are separate shapes. EPS and WMF cannot hold groups.

**Limits shared by every format** (they come from the CCX decoder, so no export can recover them): everything the discs use is drawn except one PostScript fill (drawn as its outline); PowerClip containers (about 60 files) are clipped in every format (WMF has no clipping, so the shapes inside are cut to the container exactly). Transparency lenses (30 files) are partly transparent fills in SVG and PDF/AI; EPS and WMF have no transparency, so their colour is mixed toward white. Pattern and texture fills (about 40 files) are repeated tiles in SVG (patterns), PDF/AI (tiling patterns) and EPS, and their average colour in WMF. Bitmaps embedded in drawings (about 140 files) are exported losslessly in every format: as PNG data in SVG, compressed samples in PDF/AI, image data in EPS and a DIB in WMF (WMF can only place them upright, which is how all of them are). Outlines keep their caps, corners and dashes in every format (WMF draws dashed ones as filled shapes); calligraphic pens (a stretched or turned nib, about 2,200 files) become filled shapes, and arrowheads are shapes of their own, so in an editor neither is a line you can restyle. Pantone colours (118 files) are drawn as Corel's previews show them, as no published table numbers them the way these files do. Gradient geometry follows CorelDRAW's rules as LibreOffice's libcdr implements them, checked against the previews Corel embedded in each file; conical fills and blend modes are also checked against exports from the original Gallery viewer.

## Development tools

`src/tools/java/gallery/tools` holds the tools used to work out the CCX format and check the decoder: a census of record types and fountain fill headers, a dump of one file's fills, scoring and contact sheets against the previews Corel embedded in every file, a disc inventory, and a pixel-for-pixel check of the thumbnail renderer. They are a separate Gradle source set, so they are not in the app jar. They read the catalog the app builds, so add your discs in the app first, then run one with

    ./gradlew tool -Ptool=RecordCensus --args="20000"

Each tool's class comment explains its arguments; STATUS.md lists them.

These checks guard changes to the decoders, renderer and exporters; they use every processor:

    ./gradlew regressionRecord      # before a change: checksums of every output for 3,000 files (-Pfiles=all for all)
    ./gradlew regressionCheck       # after it: lists every file and output (render, thumbnail, SVG, PDF, EPS, WMF) that changed
    ./gradlew thumbnailCheckAll     # every CCX file's thumbnail must draw exactly what the full decoder draws
    ./gradlew wiCheckAll            # every .WI photo: the Java decoder against swi32.dll, pixel for pixel

To find drawings that may decode wrongly, `./gradlew previewCheckAll` compares every CCX file with the 96 px preview CorelDRAW stored in it and ranks the files that differ most, by shape (ink where the other has none) and by colour. The ranking goes to `~/.corelgallery/preview-check.tsv` and a contact sheet of the worst files (Corel's preview beside ours) to `preview-check.png`. Many of Corel's previews are themselves stale or wrong, and they drop thin lines, so treat the list as files to look at, not failures. Differences already explained are listed in `src/tools/resources/gallery/tools/preview-differences.tsv`, and line art is recognised by its style keyword; both are set aside so new problems come first.

## License
MIT, see [LICENSE](LICENSE). This covers the code only. Corel Gallery's artwork, keyword database and `swi32.dll` belong to Corel and are not included; the app reads them from your own discs.
