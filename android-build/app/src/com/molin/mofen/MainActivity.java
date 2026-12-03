package com.molin.mofen;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    /**
     * 在线更新清单地址（公开仓库的 raw 文件）。
     * 发版时更新 update.json 里的 versionCode / versionName / apkUrl。
     */
    private static final String UPDATE_URL =
            "https://raw.githubusercontent.com/2405646728/mofen-app/main/update.json";
    private static final String UPDATE_PREFS = "mofen_update";
    private static final String KEY_SKIP_VERSION = "skip_version";

    private WebView webView;
    private long updateDownloadId = -1L;
    private final Handler pollHandler = new Handler(Looper.getMainLooper());
    private int pollAttempts = 0;
    private int safeTopPx = 0;
    private int safeBottomPx = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        // 全屏背景 + 系统栏透明；WebView 再按真实 insets 内缩，避免状态栏盖住内容。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        }
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.rgb(247, 246, 243));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);
        settings.setMediaPlaybackRequiresUserGesture(true);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new MolinBridge(), "MolinAndroid");

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(247, 246, 243));
        final FrameLayout.LayoutParams webParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        root.addView(webView, webParams);
        setContentView(root);

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = insets.getStableInsetTop();
                int bottom = insets.getStableInsetBottom();
                int sysTop = insets.getSystemWindowInsetTop();
                int sysBottom = insets.getSystemWindowInsetBottom();
                if (top == 0) top = sysTop;
                int cap = Math.round(getResources().getDisplayMetrics().density * 120f);
                if (bottom == 0 && sysBottom > 0 && sysBottom <= cap) bottom = sysBottom;

                // Android 11+ 用 systemBars 的现代 insets（手势小白条也能取到），
                // 反射调用避免低版本类加载问题。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        Class<?> type = Class.forName("android.view.WindowInsets$Type");
                        int mask = ((Integer) type.getMethod("systemBars").invoke(null)).intValue();
                        Object bars = WindowInsets.class.getMethod("getInsets", int.class)
                                .invoke(insets, mask);
                        Class<?> insetsClass = Class.forName("android.graphics.Insets");
                        int t = insetsClass.getField("top").getInt(bars);
                        int b = insetsClass.getField("bottom").getInt(bars);
                        if (t > 0) top = t;
                        if (b > 0) bottom = b;
                    } catch (Exception ignored) {}
                }

                if (top == 0) top = systemBarHeight("status_bar_height");
                if (bottom == 0) bottom = systemBarHeight("navigation_bar_height");
                safeTopPx = top;
                safeBottomPx = bottom;

                // 顶部在原生层内缩；底部保持延伸到导航栏后面，由 tabbar 自己
                // 按 --safe-bottom 留白并把背景铺到小白条区域。
                if (webParams.topMargin != top || webParams.bottomMargin != 0) {
                    webParams.topMargin = top;
                    webParams.bottomMargin = 0;
                    webView.setLayoutParams(webParams);
                }
                return insets;
            }
        });
        root.requestApplyInsets();

        webView.loadUrl("file:///android_asset/app.html");

        webView.postDelayed(new Runnable() {
            @Override public void run() {
                checkForUpdates(false);
                CloudSync.scheduleNext(MainActivity.this, false);
                if (CloudSync.shouldCatchUp(MainActivity.this)) {
                    new Thread(new Runnable() {
                        @Override public void run() {
                            CloudSync.sync(getApplicationContext());
                        }
                    }).start();
                }
            }
        }, 1800);
    }

    public class MolinBridge {
        @JavascriptInterface
        public String getVersionName() { return getAppVersionName(); }

        @JavascriptInterface
        public int getVersionCode() { return getAppVersionCode(); }

        @JavascriptInterface
        public void checkForUpdates() {
            runOnUiThread(new Runnable() {
                @Override public void run() { MainActivity.this.checkForUpdates(true); }
            });
        }

        @JavascriptInterface
        public void mirrorRecords(String json) {
            CloudSync.mirrorRecords(MainActivity.this, json);
        }

        @JavascriptInterface
        public String getMirroredRecords() {
            return CloudSync.readMirror(MainActivity.this);
        }

        @JavascriptInterface
        public String getCloudStatus() {
            return CloudSync.status(MainActivity.this).toString();
        }

        @JavascriptInterface
        public String getSafeInsets() {
            // 顶部已在原生层内缩；底部仍延伸到导航栏后面，返回 bottom 供 tabbar 留白。
            float density = getResources().getDisplayMetrics().density;
            int bottomDp = Math.round(safeBottomPx / density);
            try {
                JSONObject o = new JSONObject();
                o.put("top", 0);
                o.put("bottom", bottomDp);
                return o.toString();
            } catch (Exception e) {
                return "{\"top\":0,\"bottom\":0}";
            }
        }

        @JavascriptInterface
        public void saveCloudToken(final String token) {
            final String t = token == null ? "" : token.trim();
            if (t.isEmpty()) {
                jsCallback("__cloudTokenResult", false, "令牌为空");
                return;
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    String error = null;
                    try {
                        CloudSync.validateToken(t);
                    } catch (Exception e) {
                        error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                    final boolean ok = error == null;
                    if (ok) {
                        CloudSync.saveToken(MainActivity.this, t);
                        CloudSync.scheduleNext(MainActivity.this, false);
                    }
                    jsCallback("__cloudTokenResult", ok,
                            ok ? "云备份已开启，正在首次备份" : "验证失败：" + error);
                    if (ok) {
                        new Thread(new Runnable() {
                            @Override public void run() {
                                CloudSync.sync(getApplicationContext());
                            }
                        }).start();
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void clearCloudToken() {
            CloudSync.clearToken(MainActivity.this);
            CloudSync.scheduleNext(MainActivity.this, true);
        }

        @JavascriptInterface
        public void syncNow() {
            if (!CloudSync.isConfigured(MainActivity.this)) {
                jsCallback("__cloudSyncDone", false, "请先设置云端令牌");
                return;
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    CloudSync.Result r = CloudSync.sync(getApplicationContext());
                    jsCallback("__cloudSyncDone", r.ok, r.message);
                }
            }).start();
        }

        @JavascriptInterface
        public void openPatPage() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://github.com/settings/personal-access-tokens/new")));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("磨粉算价", text));
                            Toast.makeText(MainActivity.this, "已复制", Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception ignored) {}
                }
            });
        }
    }

    private void jsCallback(final String fn, final boolean ok, final String message) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (webView == null) return;
                try {
                    JSONObject o = new JSONObject();
                    o.put("ok", ok);
                    o.put("message", message == null ? "" : message);
                    webView.evaluateJavascript(
                            "window." + fn + "&&window." + fn + "(" + o.toString() + ");", null);
                } catch (Exception ignored) {}
            }
        });
    }

    private String getAppVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.2.3";
        }
    }

    private int getAppVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return (int) info.getLongVersionCode();
            }
            return info.versionCode;
        } catch (Exception e) {
            return 1;
        }
    }

    private void checkForUpdates(final boolean manual) {
        if (UPDATE_URL == null || UPDATE_URL.trim().isEmpty() || UPDATE_URL.contains("example.com")) {
            if (manual) Toast.makeText(this, "更新地址还没有配置", Toast.LENGTH_SHORT).show();
            return;
        }
        if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(UPDATE_URL).openConnection();
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(6000);
                    conn.setRequestProperty("User-Agent", "Molin/" + getAppVersionName());
                    int code = conn.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    JSONObject json = new JSONObject(sb.toString());
                    final int remoteCode = json.optInt("versionCode", 0);
                    final String remoteName = json.optString("versionName", "");
                    final String apkUrl = json.optString("apkUrl", "");
                    final String notes = json.optString("notes", "");
                    final int localCode = getAppVersionCode();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (remoteCode > localCode && apkUrl.startsWith("https://")) {
                                if (!manual && remoteCode <= getSkipVersion()) return;
                                showUpdateDialog(manual, remoteCode, remoteName, notes, apkUrl);
                            } else if (manual) {
                                Toast.makeText(MainActivity.this, "已经是最新版本", Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (manual) {
                                Toast.makeText(MainActivity.this, "检查更新失败，请稍后再试", Toast.LENGTH_LONG).show();
                            }
                        }
                    });
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }).start();
    }

    private int getSkipVersion() {
        return getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).getInt(KEY_SKIP_VERSION, 0);
    }

    private void saveSkipVersion(int versionCode) {
        getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_SKIP_VERSION, versionCode).apply();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private int systemBarHeight(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void showUpdateDialog(final boolean manual, final int remoteCode,
                                  String name, String notes, final String apkUrl) {
        String displayName = (name == null || name.isEmpty()) ? "新版本" : name;
        String title = "发现新版本 " + displayName;
        String noteText = (notes == null || notes.isEmpty())
                ? "有新版本可用，建议更新。" : notes;
        String message = "当前版本：" + getAppVersionName()
                + "\n\n本次更新：\n" + noteText;

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(4), dp(24), 0);

        TextView messageView = new TextView(this);
        messageView.setText(message);
        messageView.setTextSize(14);
        messageView.setTextColor(Color.rgb(35, 35, 35));
        messageView.setLineSpacing(dp(3), 1f);
        box.addView(messageView);

        final CheckBox skipBox;
        if (!manual) {
            skipBox = new CheckBox(this);
            skipBox.setText("这次更新不再提醒");
            skipBox.setTextSize(13);
            skipBox.setPadding(0, dp(12), 0, 0);
            box.addView(skipBox);
        } else {
            skipBox = null;
        }
        scroll.addView(box);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        downloadUpdate(apkUrl);
                    }
                })
                .setNegativeButton("下次更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (!manual && skipBox != null && skipBox.isChecked()) {
                            saveSkipVersion(remoteCode);
                        }
                    }
                })
                .create();
        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override public void onCancel(DialogInterface d) {
                if (!manual && skipBox != null && skipBox.isChecked()) {
                    saveSkipVersion(remoteCode);
                }
            }
        });
        dialog.show();
    }

    private void downloadUpdate(final String apkUrl) {
        if (apkUrl == null || !apkUrl.startsWith("https://")) {
            Toast.makeText(this, "更新地址必须是 HTTPS", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "请允许安装未知来源应用后重试", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(apkUrl));
            request.setTitle("磨粉算价更新");
            request.setDescription("正在下载新版本…");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS,
                    "mofen-update-" + System.currentTimeMillis() + ".apk");
            updateDownloadId = dm.enqueue(request);
            pollAttempts = 0;
            Toast.makeText(this, "开始下载更新…", Toast.LENGTH_SHORT).show();
            pollDownload();
        } catch (Exception e) {
            Toast.makeText(this, "下载更新失败", Toast.LENGTH_LONG).show();
        }
    }

    private void pollDownload() {
        if (updateDownloadId < 0) return;
        pollHandler.postDelayed(new Runnable() {
            @Override public void run() {
                pollAttempts++;
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                DownloadManager.Query query = new DownloadManager.Query().setFilterById(updateDownloadId);
                Cursor cursor = null;
                try {
                    cursor = dm.query(query);
                    if (cursor != null && cursor.moveToFirst()) {
                        int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        if (status == DownloadManager.STATUS_SUCCESSFUL) {
                            Uri uri = dm.getUriForDownloadedFile(updateDownloadId);
                            if (uri != null) {
                                installApk(uri);
                            } else {
                                Toast.makeText(MainActivity.this, "下载完成，但无法打开安装包", Toast.LENGTH_LONG).show();
                            }
                            return;
                        }
                        if (status == DownloadManager.STATUS_FAILED) {
                            Toast.makeText(MainActivity.this, "下载更新失败", Toast.LENGTH_LONG).show();
                            return;
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (cursor != null) cursor.close();
                }
                if (pollAttempts < 600) pollDownload();
            }
        }, 1000);
    }

    private void installApk(Uri uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "请允许安装未知来源应用后重试", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开安装界面", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onBackPressed() {
        if (webView == null) { finish(); return; }
        webView.evaluateJavascript(
                "(function(){try{return !!(window.__androidBack && window.__androidBack());}catch(e){return false;}})()",
                new ValueCallback<String>() {
                    @Override public void onReceiveValue(String value) {
                        if (!"true".equals(value)) finish();
                    }
                });
    }

    @Override
    protected void onDestroy() {
        pollHandler.removeCallbacksAndMessages(null);
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
