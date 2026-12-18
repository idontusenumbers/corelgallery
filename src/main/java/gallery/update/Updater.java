package gallery.update;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Updates the app from its GitHub releases. {@link #check} asks GitHub for the latest release and returns it when it is
 * newer than this copy; {@link #download} fetches the file for the way this copy was installed (the Mac app's zip, the
 * Windows .exe or the jar) and checks it against the SHA-256 digest GitHub lists for it; {@link #install} puts it in
 * place of this copy and starts a small helper that opens the new version once this one has quit.
 *
 * <p>The version of this copy is the jar's Implementation-Version, which the build takes from {@code appVersion} (the
 * tag, on a release build). Run from classes (an IDE, {@code gradlew run}), there is no version and nothing to replace,
 * so the app never checks automatically and a manual check only offers the release page.
 */
public final class Updater {
    public static final String REPO = "idontusenumbers/corelgallery";
    public static final URI RELEASES_PAGE = URI.create("https://github.com/" + REPO + "/releases/latest");
    private static final URI LATEST = URI.create("https://api.github.com/repos/" + REPO + "/releases/latest");

    private Updater() { }

    /** A release newer than this copy: its version (the tag without the v), notes (Markdown), page, and file for this copy. */
    public record Release(String version, String notes, URI page, Asset asset) { }

    /** A file attached to a release. {@code sha256} is the hex digest GitHub lists for it, or null if it lists none. */
    public record Asset(String name, URI url, long size, String sha256) { }

    /** The ways the app is installed that an update can replace, and the release file each takes. */
    public enum Kind {
        /** jpackage's Corel Gallery.app: replaced as a whole bundle. */
        MAC_APP("Corel-Gallery-macOS.zip"),
        /** Launch4j's CorelGallery.exe: the jar wrapped in an .exe. */
        WINDOWS_EXE("CorelGallery.exe"),
        /** The plain CorelGallery.jar, run with java -jar. */
        JAR("CorelGallery.jar");

        final String asset;

        Kind(String asset) { this.asset = asset; }
    }

    /** This copy: how it was installed and the file or bundle an update replaces. */
    public record Install(Kind kind, Path target) {
        /** True when the update can be written there (the folder holding the target must be writable to swap it). */
        public boolean writable() {
            Path dir = target.toAbsolutePath().getParent();
            return dir != null && Files.isWritable(dir) && Files.isWritable(target);
        }
    }

    /** This copy's version, or null when it runs from classes rather than from a built jar. */
    public static String currentVersion() {
        Package p = Updater.class.getPackage();
        String v = p == null ? null : p.getImplementationVersion();
        return v == null || v.isBlank() ? null : v;
    }

    /** How this copy was installed, or null when it cannot be updated in place (run from classes, or an unknown layout). */
    public static Install install() {
        String exe = System.getProperty("launch4j.exefile");   // set by the Launch4j wrapper (see build.gradle.kts)
        if (exe != null && !exe.isBlank()) return new Install(Kind.WINDOWS_EXE, Path.of(exe));
        Path code;
        try {
            var src = Updater.class.getProtectionDomain().getCodeSource();
            if (src == null || src.getLocation() == null) return null;
            code = Path.of(src.getLocation().toURI());
        } catch (URISyntaxException | IllegalArgumentException | SecurityException e) {
            return null;
        }
        String name = code.getFileName() == null ? "" : code.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".exe")) return new Install(Kind.WINDOWS_EXE, code);
        if (!name.endsWith(".jar") || !Files.isRegularFile(code)) return null;
        // jpackage on macOS: <name>.app/Contents/app/CorelGallery.jar
        Path app = ancestor(code, 3);
        if (isMac() && app != null && app.getFileName().toString().endsWith(".app")
                && code.getParent().getFileName().toString().equals("app")
                && code.getParent().getParent().getFileName().toString().equals("Contents"))
            return new Install(Kind.MAC_APP, app);
        if (System.getProperty("jpackage.app-path") != null) return null;   // some other jpackage image
        return new Install(Kind.JAR, code);
    }

    private static Path ancestor(Path p, int levels) {
        for (int i = 0; i < levels && p != null; i++) p = p.getParent();
        return p != null && p.getFileName() != null ? p : null;
    }

    static boolean isMac() { return System.getProperty("os.name", "").startsWith("Mac"); }

    static boolean isWindows() { return System.getProperty("os.name", "").startsWith("Windows"); }

    /** Compares versions such as 2.1 and 2.10 number by number (2.1 = 2.1.0; anything that is not a digit separates). */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("\\D+"), y = b.split("\\D+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }

    private static HttpClient client() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)   // release files redirect to GitHub's download host
                .proxy(ProxySelector.getDefault())             // honours the system's proxy settings
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    private static String userAgent() {
        String v = currentVersion();
        return "CorelGallery/" + (v == null ? "dev" : v);
    }

    /**
     * The latest release, when it is newer than {@code current}; otherwise null. {@code kind} picks the file to offer
     * (null: none, as when this copy cannot be updated in place). Throws when GitHub cannot be reached.
     */
    public static Release check(String current, Kind kind) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(LATEST)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", userAgent())
                .timeout(Duration.ofSeconds(20))
                .GET().build();
        HttpResponse<String> res = client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() == 404) return null;   // no releases yet
        if (res.statusCode() != 200) throw new IOException("GitHub answered " + res.statusCode());
        return parseRelease(res.body(), current, kind);
    }

    @SuppressWarnings("unchecked")
    static Release parseRelease(String json, String current, Kind kind) {
        Map<String, Object> r = (Map<String, Object>) Json.parse(json);
        if (Boolean.TRUE.equals(r.get("draft")) || Boolean.TRUE.equals(r.get("prerelease"))) return null;
        String tag = (String) r.get("tag_name");
        if (tag == null) return null;
        String version = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        if (current != null && compareVersions(version, current) <= 0) return null;
        String notes = r.get("body") instanceof String s ? s : "";
        URI page = r.get("html_url") instanceof String s ? URI.create(s) : RELEASES_PAGE;
        Asset asset = null;
        if (kind != null && r.get("assets") instanceof List<?> assets) {
            for (Object o : assets) {
                Map<String, Object> a = (Map<String, Object>) o;
                if (!kind.asset.equals(a.get("name"))) continue;
                String digest = a.get("digest") instanceof String d && d.startsWith("sha256:") ? d.substring(7) : null;
                long size = a.get("size") instanceof Double d ? d.longValue() : -1;
                asset = new Asset(kind.asset, URI.create((String) a.get("browser_download_url")), size, digest);
            }
        }
        return new Release(version, notes, page, asset);
    }

    /** Receives download progress: bytes so far and in all (-1 when unknown). */
    public interface Progress { void update(long done, long total); }

    /**
     * Downloads {@code asset} into a new file in {@code dir} (next to what it will replace, so that putting it in place
     * is a rename) and checks its size and SHA-256 digest. Deletes the file and throws if either is wrong.
     */
    public static Path download(Asset asset, Path dir, Progress progress) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(asset.url())
                .header("Accept", "application/octet-stream")
                .header("User-Agent", userAgent())
                .GET().build();
        HttpResponse<InputStream> res = client().send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (res.statusCode() != 200) {
            res.body().close();
            throw new IOException("The download answered " + res.statusCode());
        }
        long total = res.headers().firstValueAsLong("Content-Length").orElse(asset.size());
        Path out = Files.createTempFile(dir, ".corel-gallery-update-", ".part");
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
        boolean ok = false;
        try (InputStream in = res.body(); OutputStream os = Files.newOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            long done = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                if (Thread.interrupted()) throw new InterruptedException();
                os.write(buf, 0, n);
                sha.update(buf, 0, n);
                done += n;
                progress.update(done, total);
            }
            if (asset.size() >= 0 && done != asset.size())
                throw new IOException("The download was incomplete (" + done + " of " + asset.size() + " bytes)");
            if (asset.sha256() != null && !HexFormat.of().formatHex(sha.digest()).equalsIgnoreCase(asset.sha256()))
                throw new IOException("The download does not match the release's checksum");
            ok = true;
            return out;
        } finally {
            if (!ok) Files.deleteIfExists(out);
        }
    }

    /**
     * Puts {@code downloaded} in place of this copy and starts a helper that opens the new version once this process
     * has exited; the caller must then quit. Where the running copy can be replaced while it runs (macOS, Linux) that is
     * done here, so a failure is reported before quitting. On Windows the running .exe or jar is locked, so the helper
     * waits for this process to exit, moves the new file over it, and starts it.
     */
    public static void install(Install install, Path downloaded) throws IOException, InterruptedException {
        long pid = ProcessHandle.current().pid();
        Path target = install.target().toAbsolutePath();
        if (isWindows()) {
            installOnWindows(install.kind(), pid, downloaded, target);
            return;
        }
        if (install.kind() == Kind.MAC_APP) {
            swapMacApp(downloaded, target);
            relaunchWhenGone(pid, List.of("/usr/bin/open", target.toString()));
        } else {
            Files.move(downloaded, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            relaunchWhenGone(pid, List.of(javaCommand(), "-jar", target.toString()));
        }
    }

    /** Unpacks the zip next to the app (ditto keeps permissions, links and signatures) and swaps the bundles. */
    private static void swapMacApp(Path zip, Path app) throws IOException, InterruptedException {
        Path work = Files.createTempDirectory(app.getParent(), ".corel-gallery-update-");
        try {
            run(List.of("/usr/bin/ditto", "-x", "-k", zip.toString(), work.toString()));
            Path fresh;
            try (var list = Files.list(work)) {
                fresh = list.filter(p -> p.getFileName().toString().endsWith(".app")).findFirst()
                        .orElseThrow(() -> new IOException("The update holds no app"));
            }
            Path old = work.resolve("previous.app");
            Files.move(app, old);
            try {
                Files.move(fresh, app);
            } catch (IOException e) {
                Files.move(old, app);   // put this copy back
                throw e;
            }
            // the running copy's files stay in use until it quits: the helper deletes them afterwards
            cleanupLater.add(work);
        } catch (IOException | InterruptedException | RuntimeException e) {
            deleteTree(work);
            throw e;
        } finally {
            Files.deleteIfExists(zip);
        }
    }

    /** Folders the relaunch helper deletes once this process has exited. */
    private static final List<Path> cleanupLater = new ArrayList<>();

    private static void relaunchWhenGone(long pid, List<String> command) throws IOException {
        // sh -c SCRIPT sh PID DELETE... -- COMMAND...
        String script = "pid=$1; shift; while kill -0 \"$pid\" 2>/dev/null; do sleep 0.2; done; "
                + "while [ \"$1\" != -- ]; do rm -rf \"$1\"; shift; done; shift; exec \"$@\"";
        List<String> cmd = new ArrayList<>(List.of("/bin/sh", "-c", script, "sh", Long.toString(pid)));
        for (Path p : cleanupLater) cmd.add(p.toString());
        cmd.add("--");
        cmd.addAll(command);
        new ProcessBuilder(cmd)
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    /**
     * Writes a PowerShell script that waits for this process, moves the new file over the old one and starts it, and
     * starts that script through WMI so that it is not part of this process's job (the .exe wrapper's job can end its
     * children when it exits).
     */
    private static void installOnWindows(Kind kind, long pid, Path downloaded, Path target)
            throws IOException, InterruptedException {
        String launch = kind == Kind.JAR ? javaCommand().replaceFirst("java(\\.exe)?$", "javaw.exe") : target.toString();
        String launchArgs = kind == Kind.JAR ? "-jar \"" + target + "\"" : "";
        Path script = Files.createTempFile("corel-gallery-update-", ".ps1");
        String ps = String.join("\r\n",
                "$ErrorActionPreference = 'SilentlyContinue'",
                "Wait-Process -Id " + pid + " -Timeout 120",
                "$moved = $false",
                "for ($i = 0; $i -lt 120 -and -not $moved; $i++) {",
                "  try { Move-Item -LiteralPath " + quote(downloaded) + " -Destination " + quote(target)
                        + " -Force -ErrorAction Stop; $moved = $true } catch { Start-Sleep -Milliseconds 500 }",
                "}",
                "if (-not $moved) { Remove-Item -LiteralPath " + quote(downloaded) + " }",
                launchArgs.isEmpty()
                        ? "Start-Process -FilePath " + quote(launch)
                        : "Start-Process -FilePath " + quote(launch) + " -ArgumentList " + quote(launchArgs),
                "Remove-Item -LiteralPath $PSCommandPath",
                "");
        Files.writeString(script, "\uFEFF" + ps, StandardCharsets.UTF_8);   // the BOM tells PowerShell 5 it is UTF-8
        String line = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File \""
                + script + "\"";
        String start = "$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "
                + quote(line) + " }; exit [int]$r.ReturnValue";
        String encoded = Base64.getEncoder().encodeToString(start.getBytes(StandardCharsets.UTF_16LE));
        Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            p.destroy();
            Files.deleteIfExists(script);
            throw new IOException("Could not start the updater (PowerShell)");
        }
    }

    /** A PowerShell single-quoted string literal. */
    private static String quote(Object s) { return "'" + s.toString().replace("'", "''") + "'"; }

    /** The java launcher running this copy. */
    private static String javaCommand() {
        return ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString());
    }

    private static void run(List<String> cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroy(); throw new IOException(cmd.get(0) + " took too long"); }
        if (p.exitValue() != 0) throw new IOException(cmd.get(0) + " failed (" + p.exitValue() + ")");
    }

    private static void deleteTree(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }
}
