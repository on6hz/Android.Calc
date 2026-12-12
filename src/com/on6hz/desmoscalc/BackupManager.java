package com.on6hz.desmoscalc;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Environment;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages offline Desmos Scientific snapshots in Download/Calc/<yyMMddHHmmss>/.
 * Always loads the newest timestamped backup folder when available, falling back
 * to the APK-bundled assets/desmos/ snapshot.
 */
public class BackupManager {

    private static final String CALC_URL = "https://www.desmos.com/scientific";
    private static final String BASE_ORIGIN = "https://www.desmos.com";
    private static final String FILE_HTML = "index.html";
    private static final String FILE_CSS = "calc.css";
    private static final String FILE_JS = "calc.js";
    private static final Pattern TIMESTAMP_DIR_PATTERN = Pattern.compile("^\\d{12}$");
    private static final Pattern CSS_PATH_PATTERN = Pattern.compile("/assets/build/calculator_basic-[^\"]+\\.css");
    private static final Pattern JS_PATH_PATTERN = Pattern.compile("/assets/build/calculator_basic-[^\"]+\\.js");
    private static final Pattern ANALYTICS_SCRIPT_PATTERN = Pattern.compile("<script>\\s*var _paq[\\s\\S]*?</script>");

    public interface UpdateCallback {
        void onSuccess(String versionName);
        void onError(String message);
    }

    private final Context context;
    private volatile File activeBackupDir;

    public BackupManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public File getCalcRootDir() {
        return new File(context.getFilesDir(), "Calc");
    }

    /**
     * Ensures app files/Calc has at least one backup (seeded from APK assets if empty)
     * and selects the newest valid timestamped folder.
     */
    public synchronized void initializeActiveBackup() {
        File root = getCalcRootDir();
        if (!root.exists() && !root.mkdirs()) {
            activeBackupDir = null;
            return;
        }
        File latest = findLatestValidBackup(root);
        if (latest == null) {
            latest = seedInitialBackupFromAssets(root);
        } else {
            ensureHtmlPreloadPatch(latest);
        }
        activeBackupDir = latest;
    }

    private static final Pattern OLD_PRELOAD_STYLE_PATTERN =
            Pattern.compile("<style id=\"calc-preload-css(?:-[^\"]*)?\">[\\s\\S]*?</style>");
    private static final Pattern OLD_EARLY_SCRIPT_PATTERN =
            Pattern.compile("<script>\\(function\\(\\)\\{var o=Element\\.prototype\\.setAttribute;[\\s\\S]*?\\}\\)\\(\\);</script>");

    private void ensureHtmlPreloadPatch(File dir) {
        File htmlFile = new File(dir, FILE_HTML);
        try (FileInputStream in = new FileInputStream(htmlFile)) {
            String html = new String(readAllBytes(in), StandardCharsets.UTF_8);
            if (!html.contains("calc-preload-css-v4")) {
                html = OLD_PRELOAD_STYLE_PATTERN.matcher(html).replaceAll("");
                html = OLD_EARLY_SCRIPT_PATTERN.matcher(html).replaceAll("");
                String patched = patchHtmlForOfflineApp(html, "/assets/build/calc.css", "/assets/build/calc.js");
                writeBytes(htmlFile, patched.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
    }

    public synchronized String deleteLatestBackup() {
        File root = getCalcRootDir();
        if (!root.exists()) {
            return null;
        }
        File latest = findLatestValidBackup(root);
        if (latest == null) {
            return null;
        }
        String name = latest.getName();
        deleteRecursive(latest);
        if (latest.equals(activeBackupDir)) {
            activeBackupDir = findLatestValidBackup(root);
        }
        return name;
    }

    public String getActiveVersionLabel() {
        File dir = activeBackupDir;
        return dir != null ? dir.getName() : "bundled";
    }

    public WebResourceResponse openOfflineResource(String path) {
        if (path == null) {
            return emptyBlockedResponse();
        }
        String assetName;
        String mimeType;
        if (path.equals("/scientific") || path.equals("/scientific/") || path.equals("/")) {
            assetName = FILE_HTML;
            mimeType = "text/html";
        } else if (path.equals("/assets/build/calc.css")
                || (path.startsWith("/assets/build/calculator_basic-") && path.endsWith(".css"))) {
            assetName = FILE_CSS;
            mimeType = "text/css";
        } else if (path.equals("/assets/build/calc.js")
                || (path.startsWith("/assets/build/calculator_basic-") && path.endsWith(".js"))) {
            assetName = FILE_JS;
            mimeType = "application/javascript";
        } else {
            return emptyBlockedResponse();
        }

        try {
            InputStream stream = openFileOrAsset(assetName);
            return new WebResourceResponse(mimeType, "UTF-8", stream);
        } catch (IOException e) {
            return emptyBlockedResponse();
        }
    }

    private InputStream openFileOrAsset(String fileName) throws IOException {
        File dir = activeBackupDir;
        if (dir != null) {
            File target = new File(dir, fileName);
            if (target.isFile() && target.length() > 0) {
                return new FileInputStream(target);
            }
        }
        AssetManager assets = context.getAssets();
        return assets.open("desmos/" + fileName);
    }

    private WebResourceResponse emptyBlockedResponse() {
        return new WebResourceResponse(
                "text/plain",
                "UTF-8",
                204,
                "Blocked Offline",
                null,
                new ByteArrayInputStream(new byte[0])
        );
    }

    /**
     * Pull-to-refresh: fetches the latest Desmos Scientific HTML, CSS, and JS,
     * saves them into a brand-new Download/Calc/<yyMMddHHmmss>/ folder, and
     * switches the active offline backup to that new folder.
     */
    public void downloadNewBackup(final UpdateCallback callback) {
        new Thread(() -> {
            File root = getCalcRootDir();
            if (!root.exists() && !root.mkdirs()) {
                callback.onError("Failed to create Calc dir");
                return;
            }

            String version = nextTimestampName(root);
            File tempDir = new File(root, ".tmp_" + version);
            if (tempDir.exists()) {
                deleteRecursive(tempDir);
            }
            if (!tempDir.mkdirs()) {
                callback.onError("Failed to create temp dir");
                return;
            }

            try {
                byte[] rawHtmlBytes = httpGetBytes(CALC_URL);
                String rawHtml = new String(rawHtmlBytes, StandardCharsets.UTF_8);

                Matcher cssMatcher = CSS_PATH_PATTERN.matcher(rawHtml);
                Matcher jsMatcher = JS_PATH_PATTERN.matcher(rawHtml);
                if (!cssMatcher.find() || !jsMatcher.find()) {
                    throw new IOException("Failed to parse Desmos assets");
                }
                String cssPath = cssMatcher.group(0);
                String jsPath = jsMatcher.group(0);

                byte[] cssBytes = httpGetBytes(BASE_ORIGIN + cssPath);
                byte[] jsBytes = httpGetBytes(BASE_ORIGIN + jsPath);
                if (cssBytes.length < 10_000 || jsBytes.length < 100_000) {
                    throw new IOException("Incomplete asset download");
                }

                String patchedHtml = patchHtmlForOfflineApp(rawHtml, cssPath, jsPath);
                writeBytes(new File(tempDir, FILE_HTML), patchedHtml.getBytes(StandardCharsets.UTF_8));
                writeBytes(new File(tempDir, FILE_CSS), cssBytes);
                writeBytes(new File(tempDir, FILE_JS), jsBytes);

                String meta = "version=" + version + "\ncss=" + cssPath + "\njs=" + jsPath + "\n";
                writeBytes(new File(tempDir, "version.txt"), meta.getBytes(StandardCharsets.UTF_8));

                File finalDir = new File(root, version);
                if (!tempDir.renameTo(finalDir)) {
                    throw new IOException("Failed to save backup: " + version);
                }
                activeBackupDir = finalDir;
                callback.onSuccess(version);
            } catch (Exception e) {
                deleteRecursive(tempDir);
                callback.onError("Update failed, using offline cache");
            }
        }, "DesmosBackupUpdater").start();
    }

    private File findLatestValidBackup(File root) {
        File[] children = root.listFiles();
        if (children == null || children.length == 0) {
            return null;
        }
        Arrays.sort(children, (a, b) -> b.getName().compareTo(a.getName()));
        for (File child : children) {
            if (child.isDirectory()
                    && TIMESTAMP_DIR_PATTERN.matcher(child.getName()).matches()
                    && isValidBackupDir(child)) {
                return child;
            }
        }
        return null;
    }

    private boolean isValidBackupDir(File dir) {
        return isNonEmptyFile(new File(dir, FILE_HTML))
                && isNonEmptyFile(new File(dir, FILE_CSS))
                && isNonEmptyFile(new File(dir, FILE_JS));
    }

    private boolean isNonEmptyFile(File file) {
        return file.isFile() && file.length() > 0;
    }

    private File seedInitialBackupFromAssets(File root) {
        String version = nextTimestampName(root);
        File tempDir = new File(root, ".seed_" + version);
        if (tempDir.exists()) {
            deleteRecursive(tempDir);
        }
        if (!tempDir.mkdirs()) {
            return null;
        }
        try {
            copyAsset("desmos/" + FILE_HTML, new File(tempDir, FILE_HTML));
            copyAsset("desmos/" + FILE_CSS, new File(tempDir, FILE_CSS));
            copyAsset("desmos/" + FILE_JS, new File(tempDir, FILE_JS));
            String meta = "version=" + version + "\nsource=apk_bundled\n";
            writeBytes(new File(tempDir, "version.txt"), meta.getBytes(StandardCharsets.UTF_8));

            File finalDir = new File(root, version);
            if (tempDir.renameTo(finalDir)) {
                return finalDir;
            }
        } catch (IOException ignored) {
        }
        deleteRecursive(tempDir);
        return null;
    }

    private String nextTimestampName(File root) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss", Locale.US);
        long now = System.currentTimeMillis();
        String name = fmt.format(new Date(now));
        while (new File(root, name).exists()) {
            now += 1000L;
            name = fmt.format(new Date(now));
        }
        return name;
    }

    private String patchHtmlForOfflineApp(String html, String cssPath, String jsPath) {
        String earlyPatch = "<script>(function(){"
                + "var o=Element.prototype.setAttribute;"
                + "Element.prototype.setAttribute=function(k,v){"
                + "if(this.tagName==='TEXTAREA'&&String(k).toLowerCase()==='inputmode')return;"
                + "return o.call(this,k,v);};"
                + "try{Object.defineProperty(HTMLTextAreaElement.prototype,'inputMode',{"
                + "get:function(){return 'text';},"
                + "set:function(){this.removeAttribute('inputmode');},"
                + "configurable:true});}catch(e){}"
                + "})();</script>"
                + "<style id=\"calc-preload-css-v4\">"
                + "html,body,#main,.dcg-calc-basic-main,.dcg-calc-basic-main-wrapper,"
                + ".dcg-basic-list-container,.dcg-basic-list,.dcg-basic-list-placeholder{background:#fff!important;border:0!important;box-shadow:none!important;}"
                + ".dcg-loading-div-container,.dcg-loading-background-div,.dcg-loading-div,.dcg-answer-hint,"
                + ".dcg-basic-keypad-container,.dcg-keypad-control-bar,"
                + ".dcg-basic-calc-footer,.dcg-basic-calculator-footer,.dcg-basic-settings-container,"
                + ".dcg-header-container,.dcg-main-header-container,.dcg-add-expression-container,"
                + ".dcg-copy-evaluation-button,.dcg-exportable-evaluation__copy-wrapper,"
                + ".dcg-expression-edit-actions{display:none!important;animation:none!important;background-image:none!important;}"
                + "</style></head>";

        String patched = html
                .replace(cssPath, "/assets/build/calc.css")
                .replace(jsPath, "/assets/build/calc.js")
                .replace("window.platform = 'www';", "window.platform = 'app';")
                .replace("window.platform='www';", "window.platform='app';")
                .replace("dcg-platform=\"www\"", "dcg-platform=\"app\"")
                .replace("</head>", earlyPatch);
        patched = ANALYTICS_SCRIPT_PATTERN.matcher(patched).replaceAll("");
        return patched;
    }

    private byte[] httpGetBytes(String urlStr) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                return readAllBytes(in);
            }
        } finally {
            conn.disconnect();
        }
    }

    private void copyAsset(String assetPath, File dst) throws IOException {
        try (InputStream in = context.getAssets().open(assetPath);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    private void writeBytes(File dst, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(data);
        }
    }

    private byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private void deleteRecursive(File target) {
        if (target == null || !target.exists()) {
            return;
        }
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        target.delete();
    }
}
