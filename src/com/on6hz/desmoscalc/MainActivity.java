package com.on6hz.desmoscalc;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * Fullscreen white borderless offline Desmos Scientific wrapper.
 * - Loads strictly from the latest Download/Calc/<yyMMddHHmmss>/ folder (or APK fallback)
 * - Pull-down refresh downloads a new incremental backup folder
 * - Hotkeys: ',' -> left LaTeX, Tab -> right result, Space -> full "left = right"
 * - Single-tap empty space -> toggle DEG / RAD without collapsing keyboard
 * - Keyboard stays open in 123 mode unless user explicitly dismisses it with Back
 */
public class MainActivity extends Activity {

    private static final String START_URL = "https://www.desmos.com/scientific";

    private BackupManager backupManager;
    private PullToRefreshLayout refreshLayout;
    private CalcWebView webView;
    private int safeTopDp = 36;
    private boolean activityResumed = false;
    private volatile boolean userDismissedKeyboard = false;
    private volatile long lastKeepAliveInteractionMs = 0L;
    private boolean wasImeVisible = false;
    private Toast activeToast;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().getDecorView().setBackgroundColor(Color.WHITE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        backupManager = new BackupManager(this);
        backupManager.initializeActiveBackup();

        refreshLayout = new PullToRefreshLayout(this);
        webView = new CalcWebView(this);
        webView.setBackgroundColor(Color.WHITE);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        setupWebView();
        refreshLayout.addView(webView, new PullToRefreshLayout.LayoutParams(
                PullToRefreshLayout.LayoutParams.MATCH_PARENT,
                PullToRefreshLayout.LayoutParams.MATCH_PARENT));

        refreshLayout.setOnRefreshListener(this::handlePullToRefresh);

        refreshLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            int topPx = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && insets.getDisplayCutout() != null) {
                topPx = insets.getDisplayCutout().getSafeInsetTop();
            }
            float density = getResources().getDisplayMetrics().density;
            int minTopPx = Math.round(32f * density);
            int finalTopPx = Math.max(minTopPx, topPx + Math.round(6f * density));
            safeTopDp = Math.round(finalTopPx / density);
            applySafeTopToWebView();

            boolean imeVisible;
            int imeBottomPx;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                imeVisible = insets.isVisible(WindowInsets.Type.ime());
                imeBottomPx = imeVisible ? insets.getInsets(WindowInsets.Type.ime()).bottom : 0;
            } else {
                int sysBottom = insets.getSystemWindowInsetBottom();
                imeVisible = sysBottom > Math.round(120f * density);
                imeBottomPx = imeVisible ? sysBottom : 0;
            }
            if (refreshLayout.getPaddingBottom() != imeBottomPx) {
                refreshLayout.setPadding(0, 0, 0, imeBottomPx);
                if (imeVisible) {
                    webView.postDelayed(() -> webView.evaluateJavascript(
                            "window.__calcScrollActiveIntoView && window.__calcScrollActiveIntoView()", null), 50);
                }
            }
            handleImeVisibilityUpdate(imeVisible);
            return insets;
        });

        setContentView(refreshLayout);
        applyFullscreen();

        markKeepAliveInteraction();
        webView.loadUrl(START_URL);
        registerDynamicShortcuts();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        applyFullscreen();

        String prev = backupManager.getActiveVersionLabel();
        backupManager.initializeActiveBackup();
        String curr = backupManager.getActiveVersionLabel();
        if (!prev.equals(curr)) {
            markKeepAliveInteraction();
            webView.loadUrl(START_URL);
        } else if (!userDismissedKeyboard) {
            markKeepAliveInteraction();
            webView.postDelayed(this::focusAndShowKeyboardNative, 120);
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyFullscreen();
            if (activityResumed && !userDismissedKeyboard) {
                webView.postDelayed(this::focusAndShowKeyboardNative, 80);
            }
        }
    }

    private void markKeepAliveInteraction() {
        userDismissedKeyboard = false;
        lastKeepAliveInteractionMs = SystemClock.uptimeMillis();
    }

    private void handleImeVisibilityUpdate(boolean imeVisible) {
        if (wasImeVisible && !imeVisible) {
            if (!userDismissedKeyboard && activityResumed && hasWindowFocus()) {
                long elapsed = SystemClock.uptimeMillis() - lastKeepAliveInteractionMs;
                if (elapsed < 750L) {
                    webView.post(this::focusAndShowKeyboardNative);
                } else {
                    userDismissedKeyboard = true;
                }
            }
        } else if (imeVisible) {
            userDismissedKeyboard = false;
        }
        wasImeVisible = imeVisible;
    }

    private void focusAndShowKeyboardNative() {
        if (!activityResumed || !hasWindowFocus() || userDismissedKeyboard) {
            return;
        }
        webView.evaluateJavascript("window.__calcFocusActiveOnly && window.__calcFocusActiveOnly()", null);
        if (!webView.hasFocus()) {
            webView.requestFocus();
        }
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setKeyActionListener(new CalcWebView.KeyActionListener() {
            @Override
            public void onCopyAction(String mode) {
                markKeepAliveInteraction();
                webView.evaluateJavascript("window.__calcCopy && window.__calcCopy('" + mode + "')", null);
            }

            @Override
            public void onUnicodeSymbol(String symbol) {
                markKeepAliveInteraction();
                String escaped = symbol.replace("'", "\\'");
                webView.evaluateJavascript(
                        "window.__calcInsertUnicode && window.__calcInsertUnicode('" + escaped + "')",
                        null);
            }

            @Override
            public void onEnterOrInputActivity() {
                markKeepAliveInteraction();
            }

            @Override
            public void onBackPressedToDismissIme() {
                userDismissedKeyboard = true;
                lastKeepAliveInteractionMs = 0L;
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String host = uri.getHost();
                String path = uri.getPath();
                if ("www.desmos.com".equalsIgnoreCase(host)) {
                    return backupManager.openOfflineResource(path);
                }
                return backupManager.openOfflineResource(null);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                injectCalculatorEnhancements();
            }
        });
    }

    private void handlePullToRefresh() {
        backupManager.downloadNewBackup(new BackupManager.UpdateCallback() {
            @Override
            public void onSuccess(String versionName) {
                runOnUiThread(() -> {
                    refreshLayout.setRefreshing(false);
                    showToast("Updated: " + versionName);
                    markKeepAliveInteraction();
                    webView.loadUrl(START_URL);
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    refreshLayout.setRefreshing(false);
                    showToast(message);
                });
            }
        });
    }

    private void registerDynamicShortcuts() {
        android.content.pm.ShortcutManager sm = getSystemService(android.content.pm.ShortcutManager.class);
        if (sm == null) {
            return;
        }
        Intent intent = new Intent(this, DeleteLastBackupActivity.class);
        intent.setAction(Intent.ACTION_VIEW);
        android.content.pm.ShortcutInfo shortcut = new android.content.pm.ShortcutInfo.Builder(this, "del_last_backup")
                .setShortLabel("Del last backup")
                .setLongLabel("Del last backup")
                .setIcon(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_delete))
                .setIntent(intent)
                .build();
        sm.setDynamicShortcuts(java.util.Collections.singletonList(shortcut));
    }

    private void applyFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
        }
    }

    private void applySafeTopToWebView() {
        if (webView != null) {
            webView.evaluateJavascript(
                    "document.documentElement && document.documentElement.style.setProperty('--calc-safe-top','"
                            + safeTopDp + "px');",
                    null);
        }
    }

    private void injectCalculatorEnhancements() {
        String js = "(function(){\n"
                + "if(window.__calcEnhanced) return;\n"
                + "window.__calcEnhanced = true;\n"
                + "document.documentElement.style.setProperty('--calc-safe-top','" + safeTopDp + "px');\n"
                + "\n"
                + "// Ensure Android soft keyboard is never suppressed by Desmos inputmode='none'\n"
                + "try {\n"
                + "  var origSetAttr = Element.prototype.setAttribute;\n"
                + "  Element.prototype.setAttribute = function(k, v) {\n"
                + "    if (this.tagName === 'TEXTAREA' && String(k).toLowerCase() === 'inputmode') return;\n"
                + "    return origSetAttr.call(this, k, v);\n"
                + "  };\n"
                + "  Object.defineProperty(HTMLTextAreaElement.prototype, 'inputMode', {\n"
                + "    get: function() { return 'text'; },\n"
                + "    set: function() { this.removeAttribute('inputmode'); },\n"
                + "    configurable: true\n"
                + "  });\n"
                + "} catch(e) {}\n"
                + "function stripInputModeNone() {\n"
                + "  document.querySelectorAll('textarea').forEach(function(t){ t.removeAttribute('inputmode'); });\n"
                + "}\n"
                + "stripInputModeNone();\n"
                + "\n"
                + "var style = document.createElement('style');\n"
                + "style.id = 'calc-custom-css';\n"
                + "style.textContent = `\n"
                + "  html, body, #main, .dcg-calc-basic-main, .dcg-calc-basic-main-wrapper,\n"
                + "  .dcg-basic-list-container, .dcg-basic-list, .dcg-basic-list-placeholder {\n"
                + "    background: #ffffff !important;\n"
                + "    background-color: #ffffff !important;\n"
                + "    border: 0 !important;\n"
                + "    border-color: #ffffff !important;\n"
                + "    box-shadow: none !important;\n"
                + "    outline: none !important;\n"
                + "  }\n"
                + "  #main {\n"
                + "    position: fixed !important;\n"
                + "    inset: 0 !important;\n"
                + "    width: 100% !important;\n"
                + "    height: 100% !important;\n"
                + "    margin: 0 !important;\n"
                + "    border: 0 !important;\n"
                + "  }\n"
                + "  .dcg-basic-list-container {\n"
                + "    height: 100% !important;\n"
                + "    max-height: none !important;\n"
                + "    padding-top: var(--calc-safe-top, 36px) !important;\n"
                + "    box-sizing: border-box !important;\n"
                + "    overflow-y: auto !important;\n"
                + "    scrollbar-width: none !important;\n"
                + "  }\n"
                + "  .dcg-basic-list-container::-webkit-scrollbar { display: none !important; }\n"
                + "  .dcg-loading-div-container, .dcg-loading-background-div, .dcg-loading-div,\n"
                + "  .dcg-answer-hint,\n"
                + "  .dcg-basic-keypad-container, .dcg-keypad-control-bar,\n"
                + "  .dcg-basic-calc-footer, .dcg-basic-calculator-footer,\n"
                + "  .dcg-basic-settings-container, .dcg-header-container, .dcg-main-header-container,\n"
                + "  .dcg-add-expression-container, .dcg-copy-evaluation-button,\n"
                + "  .dcg-exportable-evaluation__copy-wrapper, .dcg-expression-edit-actions {\n"
                + "    display: none !important;\n"
                + "    animation: none !important;\n"
                + "    background-image: none !important;\n"
                + "  }\n"
                + "  .dcg-basic-expression, .dcg-basic-expression.dcg-focused,\n"
                + "  .dcg-basic-expression:not(.dcg-focused),\n"
                + "  .dcg-exp-mathquill-container, .dcg-exp-output-container,\n"
                + "  .dcg-basic-expression-value, .dcg-mq-editable-field, .dcg-mq-editable-field.dcg-focused {\n"
                + "    background: #ffffff !important;\n"
                + "    border-color: #ffffff !important;\n"
                + "    box-shadow: none !important;\n"
                + "    outline: none !important;\n"
                + "  }\n"
                + "`;\n"
                + "document.head.appendChild(style);\n"
                + "\n"
                + "var lastFocusedTa = null;\n"
                + "document.addEventListener('focusin', function(e) {\n"
                + "  if (e.target && e.target.tagName === 'TEXTAREA' && e.target.closest('.dcg-basic-expression')) {\n"
                + "    lastFocusedTa = e.target;\n"
                + "  }\n"
                + "}, true);\n"
                + "\n"
                + "function getActiveTextarea() {\n"
                + "  var focusedTa = document.querySelector('.dcg-basic-expression.dcg-focused textarea');\n"
                + "  if (focusedTa) {\n"
                + "    lastFocusedTa = focusedTa;\n"
                + "    return focusedTa;\n"
                + "  }\n"
                + "  if (lastFocusedTa && document.contains(lastFocusedTa)) {\n"
                + "    return lastFocusedTa;\n"
                + "  }\n"
                + "  var rows = document.querySelectorAll('.dcg-basic-expression');\n"
                + "  if (rows.length > 0) {\n"
                + "    var lastTa = rows[rows.length - 1].querySelector('textarea');\n"
                + "    if (lastTa) return lastTa;\n"
                + "  }\n"
                + "  return document.querySelector('textarea');\n"
                + "}\n"
                + "\n"
                + "window.__calcFocusActiveOnly = function() {\n"
                + "  try {\n"
                + "    stripInputModeNone();\n"
                + "    var cur = document.activeElement;\n"
                + "    if (cur && cur.tagName === 'TEXTAREA' && cur.closest('.dcg-basic-expression')) {\n"
                + "      lastFocusedTa = cur;\n"
                + "      return;\n"
                + "    }\n"
                + "    var ta = getActiveTextarea();\n"
                + "    if (!ta && window.Calc && Calc.focusFirstExpression) {\n"
                + "      Calc.focusFirstExpression();\n"
                + "      ta = document.querySelector('textarea');\n"
                + "    }\n"
                + "    if (ta) {\n"
                + "      ta.removeAttribute('inputmode');\n"
                + "      ta.focus();\n"
                + "    }\n"
                + "  } catch(e) {}\n"
                + "};\n"
                + "\n"
                + "window.__calcScrollActiveIntoView = function() {\n"
                + "  try {\n"
                + "    var el = document.querySelector('.dcg-basic-expression.dcg-focused')\n"
                + "        || (lastFocusedTa && document.contains(lastFocusedTa) && lastFocusedTa.closest('.dcg-basic-expression'));\n"
                + "    if (el && el.scrollIntoView) el.scrollIntoView({ block: 'nearest' });\n"
                + "  } catch(e) {}\n"
                + "};\n"
                + "\n"
                + "window.__calcFocusAndShowKeyboard = function() {\n"
                + "  window.__calcFocusActiveOnly();\n"
                + "  window.__calcScrollActiveIntoView();\n"
                + "  if (window.AndroidBridge) AndroidBridge.showKeyboard();\n"
                + "};\n"
                + "window.addEventListener('resize', function(){ setTimeout(window.__calcScrollActiveIntoView, 30); });\n"
                + "\n"
                + "function toggleDegreeMode() {\n"
                + "  try {\n"
                + "    if (window.Calc && Calc.controller && Calc.controller.model) {\n"
                + "      var m = Calc.controller.model;\n"
                + "      var next = !m.getDegreeMode();\n"
                + "      m.setDegreeMode(next);\n"
                + "      window.__calcFocusActiveOnly();\n"
                + "      if (window.AndroidBridge) AndroidBridge.onDegreeChanged(next);\n"
                + "    }\n"
                + "  } catch(e) {}\n"
                + "}\n"
                + "\n"
                + "// Track scrollTop of expression list for pull-to-refresh\n"
                + "function reportScrollTop() {\n"
                + "  var list = document.querySelector('.dcg-basic-list-container');\n"
                + "  var atTop = !list || list.scrollTop <= 1;\n"
                + "  if (window.AndroidBridge) AndroidBridge.setAtTop(atTop);\n"
                + "}\n"
                + "document.addEventListener('scroll', reportScrollTop, true);\n"
                + "\n"
                + "// Helper to read focused expression ID, left LaTeX, and right value\n"
                + "function getActiveId() {\n"
                + "  var m = window.Calc && Calc.controller && Calc.controller.model;\n"
                + "  if (!m) return null;\n"
                + "  var id = m.getFocusedExpressionId && m.getFocusedExpressionId();\n"
                + "  if (id) return id;\n"
                + "  var order = m.getExpressionOrder ? m.getExpressionOrder() : [];\n"
                + "  var focusedEl = document.querySelector('.dcg-basic-expression.dcg-focused')\n"
                + "      || (lastFocusedTa && document.contains(lastFocusedTa) && lastFocusedTa.closest('.dcg-basic-expression'));\n"
                + "  if (focusedEl) {\n"
                + "    var all = Array.prototype.slice.call(document.querySelectorAll('.dcg-basic-expression'));\n"
                + "    var idx = all.indexOf(focusedEl);\n"
                + "    if (idx >= 0 && idx < order.length) return order[idx];\n"
                + "  }\n"
                + "  for (var i = order.length - 1; i >= 0; i--) {\n"
                + "    if (m.getExpressionLatex(order[i])) return order[i];\n"
                + "  }\n"
                + "  return order.length ? order[0] : null;\n"
                + "}\n"
                + "\n"
                + "function getRightValue(id) {\n"
                + "  var m = window.Calc && Calc.controller && Calc.controller.model;\n"
                + "  if (!m || !id) return '';\n"
                + "  var idx = m.getExpressionIndex ? m.getExpressionIndex(id) : -1;\n"
                + "  var rows = document.querySelectorAll('.dcg-basic-expression');\n"
                + "  var row = (idx >= 0 && idx < rows.length) ? rows[idx] : document.querySelector('.dcg-basic-expression.dcg-focused');\n"
                + "  if (row) {\n"
                + "    var valBox = row.querySelector('.dcg-basic-expression-value');\n"
                + "    if (valBox) {\n"
                + "      var isFrac = !!valBox.querySelector('.dcg-basic-fraction-toggle.dcg-selected');\n"
                + "      var root = valBox.querySelector('.dcg-mq-root-block');\n"
                + "      if (!isFrac && root && !root.querySelector('sup, .dcg-mq-fraction')) {\n"
                + "        var txt = (root.textContent || '').replace(/^\\s*=\\s*/, '').trim();\n"
                + "        if (txt) return txt;\n"
                + "      }\n"
                + "      var sel = valBox.querySelector('.dcg-mq-selectable');\n"
                + "      if (isFrac && sel && sel.textContent) {\n"
                + "        var fracTxt = sel.textContent.replace(/^\\$+|\\$+$/g, '').replace(/^\\s*=\\s*/, '').trim();\n"
                + "        if (fracTxt) return latexToPlainMath(fracTxt);\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "  var raw = m.getExpressionValue ? m.getExpressionValue(id) : undefined;\n"
                + "  if (typeof raw === 'number' && isFinite(raw)) {\n"
                + "    return String(Number(raw.toPrecision(12)));\n"
                + "  }\n"
                + "  if (Array.isArray(raw)) return '[' + raw.join(', ') + ']';\n"
                + "  return raw !== undefined && raw !== null ? String(raw) : '';\n"
                + "}\n"
                + "\n"
                + "function isWrappedInSingleParens(s) {\n"
                + "  if (!s || s[0] !== '(' || s[s.length - 1] !== ')') return false;\n"
                + "  var depth = 0;\n"
                + "  for (var i = 0; i < s.length; i++) {\n"
                + "    if (s[i] === '(') depth++;\n"
                + "    else if (s[i] === ')') {\n"
                + "      depth--;\n"
                + "      if (depth === 0 && i < s.length - 1) return false;\n"
                + "    }\n"
                + "  }\n"
                + "  return depth === 0;\n"
                + "}\n"
                + "\n"
                + "function isSimpleAtom(s) {\n"
                + "  if (/^[0-9]+(\\.[0-9]+)?$/.test(s)\n"
                + "      || /^[a-zA-Z]$/.test(s)\n"
                + "      || /^(pi|theta|tau|ans|infinity)$/.test(s)\n"
                + "      || isWrappedInSingleParens(s)) return true;\n"
                + "  var fn = /^([a-zA-Z_\\u221A][a-zA-Z0-9_]*)(\\(.*\\))$/.exec(s);\n"
                + "  return !!(fn && isWrappedInSingleParens(fn[2]));\n"
                + "}\n"
                + "\n"
                + "function wrapIfCompound(s) {\n"
                + "  if (!s) return '';\n"
                + "  return isSimpleAtom(s) ? s : '(' + s + ')';\n"
                + "}\n"
                + "\n"
                + "function readBraceGroup(str, pos) {\n"
                + "  while (pos < str.length && (str[pos] === ' ' || str[pos] === '\\t')) pos++;\n"
                + "  if (pos >= str.length) return { text: '', next: pos };\n"
                + "  if (str[pos] === '{') {\n"
                + "    var depth = 0;\n"
                + "    var start = pos + 1;\n"
                + "    for (var i = pos; i < str.length; i++) {\n"
                + "      if (str[i] === '\\\\') { i++; continue; }\n"
                + "      if (str[i] === '{') depth++;\n"
                + "      else if (str[i] === '}') {\n"
                + "        depth--;\n"
                + "        if (depth === 0) return { text: str.slice(start, i), next: i + 1 };\n"
                + "      }\n"
                + "    }\n"
                + "    return { text: str.slice(start), next: str.length };\n"
                + "  }\n"
                + "  if (str[pos] === '\\\\') {\n"
                + "    var end = pos + 1;\n"
                + "    while (end < str.length && /[a-zA-Z]/.test(str[end])) end++;\n"
                + "    if (end === pos + 1 && end < str.length) end++;\n"
                + "    return { text: str.slice(pos, end), next: end };\n"
                + "  }\n"
                + "  return { text: str[pos], next: pos + 1 };\n"
                + "}\n"
                + "\n"
                + "function findMatchingRightBar(str, pos) {\n"
                + "  var depth = 1;\n"
                + "  for (var i = pos; i < str.length; i++) {\n"
                + "    if (str.slice(i, i + 5) === '\\\\left') { depth++; i += 4; }\n"
                + "    else if (str.slice(i, i + 6) === '\\\\right') {\n"
                + "      depth--;\n"
                + "      if (depth === 0 && str[i + 6] === '|') return i;\n"
                + "      i += 5;\n"
                + "    }\n"
                + "  }\n"
                + "  return -1;\n"
                + "}\n"
                + "\n"
                + "function latexToPlainMath(raw) {\n"
                + "  if (!raw) return '';\n"
                + "  var s = String(raw);\n"
                + "  var out = '';\n"
                + "  var i = 0;\n"
                + "  while (i < s.length) {\n"
                + "    var ch = s[i];\n"
                + "    if (ch === ' ' || ch === '\\t' || ch === '\\n') { i++; continue; }\n"
                + "    if (ch === '\\\\') {\n"
                + "      if (s.slice(i, i + 6) === '\\\\left|') {\n"
                + "        var barEnd = findMatchingRightBar(s, i + 6);\n"
                + "        if (barEnd >= 0) {\n"
                + "          out += 'abs(' + latexToPlainMath(s.slice(i + 6, barEnd)) + ')';\n"
                + "          i = barEnd + 7;\n"
                + "          continue;\n"
                + "        }\n"
                + "      }\n"
                + "      var cmdEnd = i + 1;\n"
                + "      while (cmdEnd < s.length && /[a-zA-Z]/.test(s[cmdEnd])) cmdEnd++;\n"
                + "      if (cmdEnd === i + 1) {\n"
                + "        var esc = s[cmdEnd] || '';\n"
                + "        if (esc === '{' || esc === '}' || esc === '%') out += esc;\n"
                + "        i = Math.min(s.length, cmdEnd + 1);\n"
                + "        continue;\n"
                + "      }\n"
                + "      var cmd = s.slice(i + 1, cmdEnd);\n"
                + "      i = cmdEnd;\n"
                + "      if (cmd === 'left' || cmd === 'right') {\n"
                + "        while (i < s.length && s[i] === ' ') i++;\n"
                + "        var delim = s[i] || '';\n"
                + "        if (delim === '\\\\') { i++; delim = s[i] || ''; }\n"
                + "        if (delim === '(' || delim === ')' || delim === '[' || delim === ']') out += delim;\n"
                + "        else if (delim === '{' || delim === '}') out += delim;\n"
                + "        if (i < s.length) i++;\n"
                + "        continue;\n"
                + "      }\n"
                + "      if (cmd === 'frac') {\n"
                + "        var g1 = readBraceGroup(s, i);\n"
                + "        var g2 = readBraceGroup(s, g1.next);\n"
                + "        i = g2.next;\n"
                + "        out += '(' + wrapIfCompound(latexToPlainMath(g1.text)) + '/' + wrapIfCompound(latexToPlainMath(g2.text)) + ')';\n"
                + "        continue;\n"
                + "      }\n"
                + "      if (cmd === 'sqrt') {\n"
                + "        while (i < s.length && s[i] === ' ') i++;\n"
                + "        var rootIdx = '';\n"
                + "        if (s[i] === '[') {\n"
                + "          var rb = s.indexOf(']', i + 1);\n"
                + "          if (rb >= 0) { rootIdx = s.slice(i + 1, rb); i = rb + 1; }\n"
                + "        }\n"
                + "        var rg = readBraceGroup(s, i);\n"
                + "        i = rg.next;\n"
                + "        var body = latexToPlainMath(rg.text);\n"
                + "        if (rootIdx) out += wrapIfCompound(body) + '^(1/' + wrapIfCompound(latexToPlainMath(rootIdx)) + ')';\n"
                + "        else out += '\\u221A(' + body + ')';\n"
                + "        continue;\n"
                + "      }\n"
                + "      if (cmd === 'operatorname' || cmd === 'mathrm' || cmd === 'text') {\n"
                + "        var og = readBraceGroup(s, i);\n"
                + "        i = og.next;\n"
                + "        out += latexToPlainMath(og.text);\n"
                + "        continue;\n"
                + "      }\n"
                + "      if (cmd === 'cdot' || cmd === 'times') { out += '*'; continue; }\n"
                + "      if (cmd === 'div') { out += '/'; continue; }\n"
                + "      if (cmd === 'infty') { out += 'infinity'; continue; }\n"
                + "      if (cmd === 'le') { out += '<='; continue; }\n"
                + "      if (cmd === 'ge') { out += '>='; continue; }\n"
                + "      if (cmd === 'ne') { out += '!='; continue; }\n"
                + "      if (cmd === 'pm') { out += '+-'; continue; }\n"
                + "      out += cmd;\n"
                + "      continue;\n"
                + "    }\n"
                + "    if (ch === '^' || ch === '_') {\n"
                + "      var sg = readBraceGroup(s, i + 1);\n"
                + "      i = sg.next;\n"
                + "      out += ch + wrapIfCompound(latexToPlainMath(sg.text));\n"
                + "      continue;\n"
                + "    }\n"
                + "    out += ch;\n"
                + "    i++;\n"
                + "  }\n"
                + "  return out;\n"
                + "}\n"
                + "\n"
                + "window.__calcCopy = function(mode) {\n"
                + "  try {\n"
                + "    var m = window.Calc && Calc.controller && Calc.controller.model;\n"
                + "    var id = getActiveId();\n"
                + "    if (!m || !id) return;\n"
                + "    var rawLeft = (m.getExpressionLatex(id) || '').trim();\n"
                + "    var left = latexToPlainMath(rawLeft);\n"
                + "    var right = getRightValue(id);\n"
                + "    var out = '';\n"
                + "    if (mode === 'left') {\n"
                + "      out = left;\n"
                + "    } else if (mode === 'right') {\n"
                + "      out = right;\n"
                + "    } else {\n"
                + "      out = right ? (left ? (left + ' = ' + right) : right) : left;\n"
                + "    }\n"
                + "    if (!out) {\n"
                + "      if (window.AndroidBridge) AndroidBridge.copyText('', 'Empty');\n"
                + "      return;\n"
                + "    }\n"
                + "    if (window.AndroidBridge) AndroidBridge.copyText(out, out);\n"
                + "  } catch(e) {}\n"
                + "};\n"
                + "\n"
                + "// Fallback listener for physical/virtual keyboards & Unicode symbol helpers\n"
                + "document.addEventListener('keydown', function(e) {\n"
                + "  if (e.ctrlKey || e.altKey || e.metaKey) return;\n"
                + "  if (e.key === ',' || e.code === 'Comma') { e.preventDefault(); e.stopPropagation(); window.__calcCopy('left'); }\n"
                + "  else if (e.key === 'Tab' || e.code === 'Tab') { e.preventDefault(); e.stopPropagation(); window.__calcCopy('right'); }\n"
                + "  else if (e.key === ' ' || e.code === 'Space') { e.preventDefault(); e.stopPropagation(); window.__calcCopy('all'); }\n"
                + "  else if (e.key === 'Enter') { if (window.AndroidBridge) AndroidBridge.keepKeyboardAlive(); }\n"
                + "}, true);\n"
                + "\n"
                + "var unicodeMap = {'²':'^2','³':'^3','√':'sqrt','×':'*','÷':'/','−':'-','π':'pi'};\n"
                + "window.__calcInsertUnicode = function(sym) {\n"
                + "  try {\n"
                + "    window.__calcFocusActiveOnly();\n"
                + "    if (!window.Calc || !Calc.controller) return;\n"
                + "    if (sym === '√') { Calc.controller.dispatch({type: 'keypad/type-text', text: 'sqrt'}); return; }\n"
                + "    if (sym === 'π') { Calc.controller.dispatch({type: 'keypad/type-text', text: 'pi'}); return; }\n"
                + "    if (sym === '²' || sym === '³') {\n"
                + "      Calc.controller.dispatch({type: 'keypad/type-text', text: unicodeMap[sym]});\n"
                + "      Calc.controller.dispatch({type: 'keypad/press-key', key: 'Right'});\n"
                + "      return;\n"
                + "    }\n"
                + "    if (unicodeMap[sym]) {\n"
                + "      Calc.controller.dispatch({type: 'keypad/type-text', text: unicodeMap[sym]});\n"
                + "    }\n"
                + "  } catch(e) {}\n"
                + "};\n"
                + "\n"
                + "document.addEventListener('beforeinput', function(e) {\n"
                + "  if (!e.data) return;\n"
                + "  if (e.data === ',') { e.preventDefault(); window.__calcCopy('left'); return; }\n"
                + "  if (e.data === '\\t') { e.preventDefault(); window.__calcCopy('right'); return; }\n"
                + "  if (e.data === ' ') { e.preventDefault(); window.__calcCopy('all'); return; }\n"
                + "  if (unicodeMap[e.data]) { e.preventDefault(); window.__calcInsertUnicode(e.data); }\n"
                + "}, true);\n"
                + "\n"
                + "// Keep textarea & current row focused when tapping empty whitespace (blocks Desmos placeholder dcg-tap)\n"
                + "['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click', 'dcg-tap'].forEach(function(ev) {\n"
                + "  document.addEventListener(ev, function(e) {\n"
                + "    if (!e.target.closest('.dcg-basic-expression')) {\n"
                + "      e.preventDefault();\n"
                + "      e.stopImmediatePropagation();\n"
                + "      if (ev === 'pointerdown' || ev === 'mousedown') window.__calcFocusActiveOnly();\n"
                + "    }\n"
                + "  }, true);\n"
                + "});\n"
                + "\n"
                + "// Single-tap empty space toggles DEG/RAD; long-press empty space resets without refresh\n"
                + "window.__calcResetAll = function() {\n"
                + "  if (window.AndroidBridge) AndroidBridge.keepKeyboardAlive();\n"
                + "  if (window.Calc) {\n"
                + "    if (typeof Calc.setBlank === 'function') {\n"
                + "      Calc.setBlank();\n"
                + "    } else if (Calc.controller && typeof Calc.controller.dispatch === 'function') {\n"
                + "      Calc.controller.dispatch({ type: 'clear-all' });\n"
                + "    }\n"
                + "  }\n"
                + "  setTimeout(function() { window.__calcFocusActiveOnly(); }, 30);\n"
                + "};\n"
                + "var tapStartX = 0, tapStartY = 0, tapStartMs = 0, tapMoved = false;\n"
                + "var longPressTimer = null, longPressFired = false;\n"
                + "document.addEventListener('touchstart', function(e) {\n"
                + "  reportScrollTop();\n"
                + "  tapMoved = false;\n"
                + "  longPressFired = false;\n"
                + "  clearTimeout(longPressTimer);\n"
                + "  tapStartMs = Date.now();\n"
                + "  if (e.touches && e.touches[0]) {\n"
                + "    tapStartX = e.touches[0].clientX;\n"
                + "    tapStartY = e.touches[0].clientY;\n"
                + "  }\n"
                + "  if (e.target.closest('.dcg-basic-expression')) {\n"
                + "    if (window.AndroidBridge) AndroidBridge.keepKeyboardAlive();\n"
                + "  } else {\n"
                + "    e.stopImmediatePropagation();\n"
                + "    longPressTimer = setTimeout(function() {\n"
                + "      longPressTimer = null;\n"
                + "      if (!tapMoved) {\n"
                + "        longPressFired = true;\n"
                + "        window.__calcResetAll();\n"
                + "      }\n"
                + "    }, " + android.view.ViewConfiguration.getLongPressTimeout() + ");\n"
                + "  }\n"
                + "}, {capture: true, passive: true});\n"
                + "document.addEventListener('touchmove', function(e) {\n"
                + "  if (e.touches && e.touches[0]) {\n"
                + "    if (Math.abs(e.touches[0].clientX - tapStartX) > 10 || Math.abs(e.touches[0].clientY - tapStartY) > 10) {\n"
                + "      tapMoved = true;\n"
                + "      clearTimeout(longPressTimer);\n"
                + "    }\n"
                + "  }\n"
                + "}, {capture: true, passive: true});\n"
                + "document.addEventListener('touchcancel', function() {\n"
                + "  clearTimeout(longPressTimer);\n"
                + "}, {capture: true, passive: true});\n"
                + "document.addEventListener('touchend', function(e) {\n"
                + "  clearTimeout(longPressTimer);\n"
                + "  if (longPressFired) {\n"
                + "    e.preventDefault();\n"
                + "    e.stopImmediatePropagation();\n"
                + "    return;\n"
                + "  }\n"
                + "  if (tapMoved || (Date.now() - tapStartMs) > 350) return;\n"
                + "  if (e.target.closest('.dcg-basic-expression')) {\n"
                + "    setTimeout(function() { window.__calcFocusAndShowKeyboard(); }, 10);\n"
                + "  } else {\n"
                + "    e.preventDefault();\n"
                + "    e.stopImmediatePropagation();\n"
                + "    toggleDegreeMode();\n"
                + "  }\n"
                + "}, {capture: true, passive: false});\n"
                + "\n"
                + "var waitTimer = setInterval(function() {\n"
                + "  if (window.Calc && Calc.controller && Calc.controller.model) {\n"
                + "    clearInterval(waitTimer);\n"
                + "    Calc.controller.isKeypadEnabled = function() { return false; };\n"
                + "    var ph = document.querySelector('.dcg-basic-list-placeholder');\n"
                + "    if (ph) ph.setAttribute('tapboundary', 'true');\n"
                + "    stripInputModeNone();\n"
                + "    reportScrollTop();\n"
                + "    setTimeout(function() { window.__calcFocusAndShowKeyboard(); }, 160);\n"
                + "  }\n"
                + "}, 60);\n"
                + "})();";

        webView.evaluateJavascript(js, null);
    }

    private void showToast(String msg) {
        if (activeToast != null) {
            activeToast.cancel();
        }
        activeToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT);
        activeToast.show();
    }

    private final class AndroidBridge {
        @JavascriptInterface
        public void copyText(final String text, final String toastMsg) {
            runOnUiThread(() -> {
                markKeepAliveInteraction();
                if (text != null && !text.isEmpty()) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("DesmosCalc", text));
                    }
                    webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                showToast(toastMsg);
            });
        }

        @JavascriptInterface
        public void setAtTop(final boolean atTop) {
            refreshLayout.setChildAtTop(atTop);
        }

        @JavascriptInterface
        public void onDegreeChanged(final boolean isDeg) {
            runOnUiThread(() -> {
                webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                showToast(isDeg ? "DEG" : "RAD");
                if (!userDismissedKeyboard) {
                    lastKeepAliveInteractionMs = SystemClock.uptimeMillis();
                    focusAndShowKeyboardNative();
                }
            });
        }

        @JavascriptInterface
        public void keepKeyboardAlive() {
            runOnUiThread(() -> markKeepAliveInteraction());
        }

        @JavascriptInterface
        public void showKeyboard() {
            runOnUiThread(() -> {
                markKeepAliveInteraction();
                focusAndShowKeyboardNative();
                webView.postDelayed(() -> focusAndShowKeyboardNative(), 80);
            });
        }
    }
}
