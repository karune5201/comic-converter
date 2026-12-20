package com.manga.comicconv;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 主界面。Material Design 3 + 响应式布局。
 *
 * 按 MD3 断点分两种排布：
 *  - compact（宽度 < 600dp，手机竖屏）：单列滚动 + 底部固定操作区
 *  - medium / expanded（平板、手机横屏）：左右双栏
 *      左栏 = 设置（来源 / 格式）+ 底部操作区
 *      右栏 = 书目列表 + 运行记录
 *
 * 清单里声明了 configChanges，旋转或分屏改尺寸时 Activity 不会重建，
 * 所以这里在 onConfigurationChanged 里主动重建界面，并把输入内容、书目勾选、
 * 日志、进度都搬过去，用户看不到状态丢失。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "comicconv";
    private static final int REQ_PERM = 100;
    /** 安装会话的 requestCode（结果广播用它区分） */
    private static final int REQ_INSTALL = 200;
    /** 启动时静默查更新的最小间隔 */
    private static final long AUTO_CHECK_GAP_MS = 12 * 60 * 60 * 1000L;
    /** 探测外部存储根目录可写性用的临时目录名（用完就删） */
    private static final String PROBE_DIR = ".comicconv_perm_probe";
    /** 列表最多直接铺多少行，超出的走弹窗挑选 */
    private static final int MAX_INLINE_ROWS = 400;
    /** 内联日志保留的尾部行数 */
    private static final int LOG_TAIL_LINES = 30;

    private Md3 md3;
    private FrameLayout rootView;

    private EditText inPath, outPath, authorBox, pdfUserPwd, pdfOwnerPwd, cbzPwdOut;
    private TextView statusText, logText, countText, formatHint, versionText, updateHint;
    private Button updateBtn;
    private boolean updating;
    private Md3.LinearProgress pageBar;
    private Button scanBtn, convertBtn, cancelBtn, pickBtn;
    private LinearLayout listBox, permCard, kindleRow, rtlRow, pdfOutRow, cbzOutRow;
    private Md3.Switch rtlSw;
    private ScrollView pageScroll;

    private final List<TextView> chips = new ArrayList<>();
    private int outFormat = Converter.OUT_PDF;

    private final List<Scanner.Item> items = new ArrayList<>();
    /** 与 items 等长，null 表示该项没铺出来（超过上限） */
    private final List<CheckBox> itemBoxes = new ArrayList<>();
    private final StringBuilder log = new StringBuilder();

    // 界面重建时用来搬运的状态
    private String stIn = "", stOut = "", stAuthor = "";
    private String stPdfUserPwd = "", stPdfOwnerPwd = "";
    private String stCbzPwdOut = "";
    private boolean stRec = true, stRtl = true, stOw = false, stKs = false;
    private boolean busy;

    /** 输入文件密码（按绝对路径），只在内存里；遇到加密文件时弹框询问 */
    private final Map<String, String> inputPwds = new HashMap<>();
    /** 探测序号：扫描/转换并发触发时，只认最新一次 */
    private int probeSeq;
    /** 正在探测/询问输入密码（转换前检查用），防止连点「开始转换」 */
    private boolean probing;

    private static final String[] FMT_NAMES = {"PDF", "EPUB", "CBZ", "MOBI", "图片"};
    private static final String[] FMT_HINTS = {
            "图直接放进去，不重新压一遍，画质一点不掉",
            "按页排好，图原样放。新 Kindle 也能直接看",
            "把原图打个包，最省事，体积跟原图差不多",
            "老格式了，一张图超过 127KB 就可能显示不出来，漫画页基本都超",
            "每页存成一张图，还是原来的文件，给别的软件用最方便",
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int bi = i.getIntExtra(ConvertService.EX_BOOK_INDEX, 0);
            int bt = i.getIntExtra(ConvertService.EX_BOOK_TOTAL, 0);
            String name = i.getStringExtra(ConvertService.EX_BOOK_NAME);
            int pg = i.getIntExtra(ConvertService.EX_PAGE, 0);
            int pt = i.getIntExtra(ConvertService.EX_PAGE_TOTAL, 0);
            String line = i.getStringExtra(ConvertService.EX_LINE);
            boolean done = i.getBooleanExtra(ConvertService.EX_DONE, false);

            if (pt > 0) {
                if (pageBar != null) pageBar.setFraction(pg / (float) pt);
                if (statusText != null) {
                    statusText.setText("(" + (bi + 1) + "/" + bt + ") " + shortName(name)
                            + "   " + pg + "/" + pt + " 页");
                }
            } else if (name != null && !name.isEmpty()) {
                if (statusText != null) {
                    statusText.setText("(" + (bi + 1) + "/" + bt + ") " + shortName(name));
                }
            }
            if (line != null) appendLog(line);
            if (done) {
                if (statusText != null) {
                    statusText.setText(line != null ? line : "完成了");
                    statusText.setTextColor(md3.primary);
                }
                setBusy(false);
                if (pageBar != null) pageBar.setFraction(1f);
            }
        }
    };

    private static String shortName(String s) {
        if (s == null) return "";
        return s.length() > 26 ? s.substring(0, 24) + "…" : s;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        md3 = new Md3(this);
        applySystemBars();
        loadPrefs();          // 先把状态读进来，buildUi 才能拿到正确的开关初值
        buildUi();
        applyState();         // 把默认目录/上次设置写回输入框，不然一进来是空的
        IntentFilter f = new IntentFilter(ConvertService.BC_PROGRESS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            registerReceiver(receiver, f,
                    Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_NOT_EXPORTED : 0);
        } else {
            registerReceiver(receiver, f);   // 三参重载 API 26 才有
        }
        refreshPermState();
        ensureDirs();          // 默认的漫画/输出目录，缺了就建
        setBusy(ConvertService.running);
        registerInstallReceiver();
        autoCheckUpdate();
    }

    /** 系统安装结果广播（PackageInstaller 回传） */
    private BroadcastReceiver installReceiver;

    private void registerInstallReceiver() {
        installReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE);
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    // 系统要用户点确认，把它的确认界面拉起来
                    Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        try {
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(confirm);
                        } catch (Throwable t) {
                            toast("打不开安装确认界面");
                        }
                    }
                } else if (status == PackageInstaller.STATUS_SUCCESS) {
                    appendLog("安装完成");
                    setUpdateHint("安装完成，重启应用生效");
                } else {
                    String m = msg != null ? msg : ("状态 " + status);
                    appendLog("✗ 安装未完成：" + m);
                    setUpdateHint("安装未完成：" + m);
                    toast("安装未完成：" + m);
                }
            }
        };
        IntentFilter f = new IntentFilter(Installer.ACTION_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            // 结果来自系统（PackageInstaller），系统广播不受导出限制
            registerReceiver(installReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installReceiver, f);
        }
    }

    /**
     * 启动时静默查一次更新：真正的网络请求放在后台线程，
     * 只有发现新版本才弹提示，没网/失败都不打扰用户。
     */
    private void autoCheckUpdate() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            long last = p.getLong("lastUpdateCheck", 0L);
            if (System.currentTimeMillis() - last < AUTO_CHECK_GAP_MS) return;
            p.edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply();
        } catch (Throwable ignore) {
            return;
        }
        checkForUpdate(false);
    }

    private void applySystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(md3.surface);
            getWindow().setNavigationBarColor(md3.surface);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // 深色时要显式清零：否则从浅色切到深色后，旧的「深色图标」标志还留着，
            // 状态栏图标就变成深色字压在深色底上看不见了
            int flags = 0;
            if (!md3.dark) {
                flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    // ================= 界面搭建 =================

    private void buildUi() {
        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(md3.surface);

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setBackgroundColor(md3.surface);
        main.addView(md3.topAppBar("漫画转换器", "原图直接打包，不重新压缩"));

        if (md3.isTwoPane()) {
            main.addView(buildTwoPane(), lpWeightV(1f));
        } else {
            main.addView(buildSingleColumn(), lpWeightV(1f));
            main.addView(buildActionArea(false));
        }
        rootView.addView(main);
        setContentView(rootView);
        applyInsets();
    }

    /**
     * 把底部系统栏（手势导航条）的高度垫到根布局下面，
     * 否则「开始转换 / 取消」那一排按钮会被导航条压住。
     * 键盘弹出时同样把操作区顶上去，输入框不会被挡。
     */
    @SuppressWarnings("deprecation")
    private void applyInsets() {
        rootView.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            if (v.getPaddingBottom() != bottom) v.setPadding(0, 0, 0, bottom);
            return insets;
        });
        rootView.requestApplyInsets();
    }

    /** 竖向占满剩余高度 */
    private static LinearLayout.LayoutParams lpWeightV(float w) {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, w);
    }

    /** 横向占满剩余宽度 */
    private static LinearLayout.LayoutParams lpWeightH(float w) {
        return new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    /** 手机竖屏：单列滚动 */
    private View buildSingleColumn() {
        pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, md3.dp(4), 0, md3.dp(12));

        content.addView(buildPermCard());
        content.addView(buildSourceCard());
        content.addView(buildFormatCard());
        content.addView(buildListCard());
        content.addView(buildLogCard());
        content.addView(buildAboutCard());
        pageScroll.addView(content);
        return pageScroll;
    }

    /** 平板 / 横屏：左右双栏 */
    private View buildTwoPane() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);

        // ---- 左栏：设置 + 操作区 ----
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        int leftW = md3.isExpanded() ? md3.dp(400) : md3.dp(340);
        left.setLayoutParams(new LinearLayout.LayoutParams(
                leftW, ViewGroup.LayoutParams.MATCH_PARENT));
        left.setBackgroundColor(md3.surfaceContainerLow);

        ScrollView ls = new ScrollView(this);
        ls.setFillViewport(true);
        LinearLayout lc = new LinearLayout(this);
        lc.setOrientation(LinearLayout.VERTICAL);
        lc.setPadding(0, md3.dp(4), 0, md3.dp(8));
        lc.addView(buildPermCard());
        lc.addView(buildSourceCard());
        lc.addView(buildFormatCard());
        lc.addView(buildAboutCard());
        ls.addView(lc);
        left.addView(ls, lpWeightV(1f));

        left.addView(buildActionArea(true));
        body.addView(left);

        // 双栏之间的分隔线
        View sep = new View(this);
        sep.setLayoutParams(new LinearLayout.LayoutParams(
                md3.dp(1), ViewGroup.LayoutParams.MATCH_PARENT));
        sep.setBackgroundColor(md3.outlineVariant);
        body.addView(sep);

        // ---- 右栏：书目 + 记录 ----
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        LinearLayout rc = new LinearLayout(this);
        rc.setOrientation(LinearLayout.VERTICAL);
        int pad = md3.isExpanded() ? md3.dp(20) : md3.dp(8);
        rc.setPadding(pad, md3.dp(4), pad, md3.dp(16));
        rc.addView(buildListCard());
        rc.addView(buildLogCard());
        pageScroll.addView(rc);
        right.addView(pageScroll, lpWeightV(1f));
        body.addView(right);
        return body;
    }

    private View buildPermCard() {
        permCard = md3.card();
        permCard.setBackground(md3.stroked(md3.tertiaryContainer, md3.tertiary,
                md3.dp(1), md3.shapeMedium()));
        TextView hint = md3.bodySmall("得开「所有文件访问」权限，不然读不到漫画文件夹\n"
                + "Android 11 以后对压缩包这类文件管得比较严\n"
                + "路径：设置 → 应用 → 漫画转换器 → 权限 → 所有文件访问", md3.onTertiaryContainer);
        permCard.addView(hint);
        Button b = md3.filledButton("去开权限");
        b.setOnClickListener(v -> requestAllFiles());
        permCard.addView(marginTop(b, 12));
        return permCard;
    }

    private View buildSourceCard() {
        LinearLayout c = md3.card();
        c.addView(md3.cardHeader("选文件"));

        inPath = new EditText(this);
        watchPath(inPath);
        c.addView(md3.textField("漫画目录或图片文件", inPath));

        outPath = new EditText(this);
        watchPath(outPath);
        c.addView(md3.textField("输出目录", outPath));

        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, md3.dp(4), 0, 0);
        scanBtn = md3.filledButton("扫描");
        scanBtn.setOnClickListener(v -> doScan());
        r.addView(scanBtn);
        c.addView(r);
        return c;
    }

    /**
     * 目录输入框改完就落盘。
     * 以前只在点「开始转换」时 savePrefs()，所以只改目录、不转换，
     * 杀掉进程再打开就退回默认值了。
     */
    private void watchPath(EditText e) {
        e.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                savePrefsQuiet();
            }
        });
    }

    /** 只存路径这类字段，控件还没建好或正在销毁时不炸 */
    private void savePrefsQuiet() {
        try {
            if (inPath == null || outPath == null) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("in", inPath.getText().toString().trim())
                    .putString("out", outPath.getText().toString().trim())
                    .apply();
        } catch (Throwable ignore) {}
    }

    private View buildFormatCard() {
        LinearLayout c = md3.card();
        c.addView(md3.cardHeader("输出格式"));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        // 重建界面时必须清空：否则旧控件留在列表里，selectFormat 会去改那些
        // 已经不在界面上的实例，真正显示的 chip 反而拿不到选中色。
        chips.clear();
        for (int i = 0; i < FMT_NAMES.length; i++) {
            final int idx = i;
            TextView chip = md3.filterChip(FMT_NAMES[i]);
            chip.setOnClickListener(v -> selectFormat(idx));
            chips.add(chip);
            chipRow.addView(chip);
        }
        c.addView(chipRow);

        formatHint = md3.bodySmall("", md3.onSurfaceVariant);
        formatHint.setPadding(md3.dp(3), md3.dp(10), 0, 0);
        c.addView(formatHint);

        c.addView(md3.divider());

        c.addView(md3.switchRow("包含子目录", "连里面的文件夹一起扫", stRec,
                v -> stRec = v));

        rtlRow = md3.switchRow("从右往左翻页", "日漫一般从右往左翻", stRtl,
                v -> stRtl = v);
        rtlSw = md3.switchOf(rtlRow);
        c.addView(rtlRow);

        c.addView(md3.switchRow("同名文件直接覆盖", "关掉就自动加序号", stOw,
                v -> stOw = v));

        kindleRow = new LinearLayout(this);
        kindleRow.setOrientation(LinearLayout.VERTICAL);
        kindleRow.addView(md3.switchRow("Kindle 兼容模式", "图太大的话压小一点，画质会降", stKs,
                v -> stKs = v));
        kindleRow.setVisibility(outFormat == Converter.OUT_MOBI ? View.VISIBLE : View.GONE);
        c.addView(kindleRow);

        c.addView(md3.divider());
        authorBox = new EditText(this);
        c.addView(md3.textField("作者，可以不填", authorBox));

        pdfOutRow = new LinearLayout(this);
        pdfOutRow.setOrientation(LinearLayout.VERTICAL);
        pdfOutRow.setVisibility(outFormat == Converter.OUT_PDF ? View.VISIBLE : View.GONE);
        pdfUserPwd = new EditText(this);
        pdfUserPwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pdfOutRow.addView(md3.textField("PDF 打开密码（留空不加密）", pdfUserPwd, true));
        pdfOwnerPwd = new EditText(this);
        pdfOwnerPwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pdfOutRow.addView(md3.textField("PDF 权限密码（留空同打开密码）", pdfOwnerPwd, true));
        c.addView(pdfOutRow);

        cbzOutRow = new LinearLayout(this);
        cbzOutRow.setOrientation(LinearLayout.VERTICAL);
        cbzOutRow.setVisibility(outFormat == Converter.OUT_CBZ ? View.VISIBLE : View.GONE);
        cbzPwdOut = new EditText(this);
        cbzPwdOut.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        cbzOutRow.addView(md3.textField("CBZ 密码（留空不加密）", cbzPwdOut, true));
        c.addView(cbzOutRow);
        return c;
    }

    private View buildListCard() {
        LinearLayout c = md3.card();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(md3.cardHeader("选要转的书"), lpWeightH(1f));
        pickBtn = md3.textButton("批量选择");
        pickBtn.setOnClickListener(v -> showPickDialog());
        head.addView(pickBtn);
        c.addView(head);

        countText = md3.bodySmall("还没扫描", md3.onSurfaceVariant);
        c.addView(countText);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, md3.dp(8), 0, md3.dp(4));
        Button all = md3.textButton("全选");
        all.setOnClickListener(v -> setAll(true));
        btns.addView(all);
        Button none = md3.textButton("取消全选");
        none.setOnClickListener(v -> setAll(false));
        btns.addView(none);
        c.addView(btns);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        c.addView(listBox);
        return c;
    }

    private View buildLogCard() {
        LinearLayout c = md3.card();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(md3.cardHeader("记录"), lpWeightH(1f));
        Button full = md3.textButton("查看全部");
        full.setOnClickListener(v -> showLogDialog());
        head.addView(full);
        c.addView(head);

        logText = md3.bodySmall("还没开始", md3.onSurfaceVariant);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextSize(11);
        logText.setBackground(md3.filled(md3.surfaceContainerHighest, md3.shapeSmall()));
        if (md3.isTwoPane()) logText.setMinHeight(md3.dp(96));
        int p = md3.dp(12);
        logText.setPadding(p, p, p, p);
        c.addView(logText);
        return c;
    }

    /** 关于卡片：版本号 + 检查更新。更新只走 GitHub Release，不依赖应用商店 */
    private View buildAboutCard() {
        LinearLayout c = md3.card();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(md3.cardHeader("关于"), lpWeightH(1f));
        updateBtn = md3.textButton("检查更新");
        updateBtn.setOnClickListener(v -> checkForUpdate(true));
        head.addView(updateBtn);
        c.addView(head);

        versionText = md3.bodySmall("当前版本 " + appVersionText(), md3.onSurfaceVariant);
        c.addView(versionText);

        updateHint = md3.bodySmall("", md3.onSurfaceVariant);
        updateHint.setVisibility(View.GONE);
        c.addView(updateHint);
        return c;
    }

    /** 读版本号，读不到就给个占位，别因为拿不到版本让整页崩掉 */
    private String appVersionText() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 当前版本号（比较用） */
    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "0";
        }
    }

    /**
     * 查更新。manual=true 是用户点按钮，一定会给反馈；
     * manual=false 是启动时静默查，只有真有新版本才提示。
     */
    private void checkForUpdate(boolean manual) {
        if (updating) {
            if (manual) toast("正在更新，稍等");
            return;
        }
        if (manual) {
            setUpdateHint("正在检查…");
            updateBtn.setEnabled(false);
        }
        new Thread(() -> {
            Updater.Release r = null;
            String err = null;
            try {
                r = Updater.checkLatest();
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.toString();
            }
            final Updater.Release rel = r;
            final String error = err;
            runOnUiThread(() -> {
                updateBtn.setEnabled(true);
                if (error != null) {
                    if (manual) {
                        setUpdateHint("检查失败：" + error);
                        appendLog("✗ 检查更新失败：" + error);
                    }
                    return;
                }
                final String cur = appVersion();
                if (!Updater.isNewer(rel.version, cur)) {
                    setUpdateHint("已是最新版本（" + rel.tag + "）");
                    if (manual) toast("已是最新版本");
                    return;
                }
                setUpdateHint("有新版本 " + rel.tag + "（当前 " + cur + "）");
                showUpdateDialog(rel, cur);
            });
        }).start();
    }

    private void setUpdateHint(String s) {
        if (updateHint == null) return;
        if (s == null || s.isEmpty()) {
            updateHint.setVisibility(View.GONE);
        } else {
            updateHint.setVisibility(View.VISIBLE);
            updateHint.setText(s);
        }
    }

    private void showUpdateDialog(final Updater.Release rel, String cur) {
        String body = "新版本 " + rel.tag + "，当前 " + cur + "。";
        if (rel.apkSize > 0) {
            body += "\n安装包 " + (rel.apkSize / 1024 / 1024) + " MB。";
        }
        body += "\n\n下载完会交给系统安装，你还要在系统弹窗里点一次确认。";
        String notes = rel.notes;
        if (notes != null && notes.trim().length() > 0) {
            String n = notes.trim();
            if (n.length() > 600) n = n.substring(0, 600) + "…";
            body += "\n\n" + n;
        }
        md3.dialog("发现新版本",
                md3.scrollWrap(md3.bodyMedium(body, md3.onSurfaceVariant), 360),
                "立即更新", () -> startUpdate(rel),
                "以后再说", null).show();
    }

    /** 下载 + 交给系统安装 */
    private void startUpdate(final Updater.Release rel) {
        if (updating) return;
        updating = true;
        updateBtn.setEnabled(false);
        final File dest = new File(getCacheDir(), "update.apk");
        appendLog("开始下载 " + rel.apkName);
        new Thread(() -> {
            String err = null;
            try {
                Updater.download(rel, dest, pct -> runOnUiThread(() -> {
                    setUpdateHint("下载中 " + pct + "%");
                }));
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.toString();
            }
            final String error = err;
            runOnUiThread(() -> {
                updating = false;
                updateBtn.setEnabled(true);
                if (error != null) {
                    setUpdateHint("下载失败：" + error);
                    appendLog("✗ 下载失败：" + error);
                    toast("下载失败：" + error);
                    return;
                }
                setUpdateHint("下载完成，等待安装");
                appendLog("下载完成，交给系统安装");
                installDownloaded(dest);
            });
        }).start();
    }

    /** 交给 PackageInstaller；没给「安装未知应用」权限就先带用户去开 */
    private void installDownloaded(File apk) {
        if (!Installer.canInstall(this)) {
            toast("需要允许「安装未知应用」，开完再点一次检查更新");
            Installer.openUnknownSourcesSetting(this);
            return;
        }
        try {
            Installer.install(this, apk, REQ_INSTALL);
        } catch (Throwable t) {
            String m = t.getMessage() != null ? t.getMessage() : t.toString();
            setUpdateHint("安装失败：" + m);
            appendLog("✗ 安装失败：" + m);
            toast("安装失败：" + m);
        }
    }

    /** 操作区：状态 + 进度 + 按钮。手机在屏幕底部，平板在左栏底部。 */
    private View buildActionArea(boolean inPane) {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setBackgroundColor(inPane ? md3.surfaceContainerHigh : md3.surfaceContainerLow);
        int px = md3.dp(16);
        f.setPadding(px, md3.dp(12), px, md3.dp(14));
        if (!inPane) f.setElevation(md3.dp(3));

        statusText = md3.bodySmall("准备好了", md3.onSurfaceVariant);
        f.addView(statusText);

        pageBar = md3.new LinearProgress();
        f.addView(marginTop(pageBar, 10));

        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, md3.dp(12), 0, 0);
        convertBtn = md3.filledButton("开始转换");
        convertBtn.setOnClickListener(v -> doConvert());
        r.addView(convertBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cancelBtn = md3.outlinedButton("取消");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(md3.dp(10), 0, 0, 0);
        cancelBtn.setLayoutParams(clp);
        cancelBtn.setOnClickListener(v -> doCancel());
        r.addView(cancelBtn);
        f.addView(r);
        return f;
    }

    private <T extends View> T marginTop(T v, float d) {
        ViewGroup.LayoutParams old = v.getLayoutParams();
        LinearLayout.LayoutParams lp = old instanceof LinearLayout.LayoutParams
                ? (LinearLayout.LayoutParams) old
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = md3.dp(d);
        v.setLayoutParams(lp);
        return v;
    }

    private void selectFormat(int idx) {
        outFormat = idx;
        for (int i = 0; i < chips.size(); i++) {
            md3.chipStyle(chips.get(i), i == idx);
        }
        if (formatHint != null) formatHint.setText(FMT_HINTS[idx]);
        if (kindleRow != null) {
            kindleRow.setVisibility(idx == Converter.OUT_MOBI ? View.VISIBLE : View.GONE);
        }
        if (pdfOutRow != null) {
            pdfOutRow.setVisibility(idx == Converter.OUT_PDF ? View.VISIBLE : View.GONE);
        }
        if (cbzOutRow != null) {
            cbzOutRow.setVisibility(idx == Converter.OUT_CBZ ? View.VISIBLE : View.GONE);
        }
        if (rtlRow != null) {
            boolean on = idx == Converter.OUT_EPUB;
            rtlRow.setEnabled(on);
            rtlRow.setAlpha(on ? 1f : 0.4f);
            if (rtlSw != null) rtlSw.setEnabled(on);
        }
        // 记住上次选的格式，下次打开直接落在这一项
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("fmt", idx).apply();
        } catch (Throwable ignore) {}
    }

    // ================= 旋转 / 分屏 =================

    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        // 深浅色切换交给系统重建，这里只处理尺寸变化
        captureState();
        md3 = new Md3(this);
        applySystemBars();
        buildUi();
        applyState();
    }

    private void captureState() {
        if (inPath != null) stIn = inPath.getText().toString();
        if (outPath != null) stOut = outPath.getText().toString();
        if (authorBox != null) stAuthor = authorBox.getText().toString();
        if (pdfUserPwd != null) stPdfUserPwd = pdfUserPwd.getText().toString();
        if (pdfOwnerPwd != null) stPdfOwnerPwd = pdfOwnerPwd.getText().toString();
        if (cbzPwdOut != null) stCbzPwdOut = cbzPwdOut.getText().toString();
    }

    private void applyState() {
        inPath.setText(stIn);
        outPath.setText(stOut);
        authorBox.setText(stAuthor);
        pdfUserPwd.setText(stPdfUserPwd);
        pdfOwnerPwd.setText(stPdfOwnerPwd);
        cbzPwdOut.setText(stCbzPwdOut);
        selectFormat(outFormat);
        rebuildList();
        renderLogTail();
        setBusy(busy);
        updatePermCard();   // 重建会新建一张默认可见的卡片，这里必须重查一次
    }

    // ================= 权限 =================

    private boolean hasAllFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) return true;
            // 只有「真能写进去」才算拿到权限。
            // 光看 list() 不行：Android 11+ 没权限时 list() 常常返回空数组而不是 null，
            // 那样会误判成已授权，权限卡片被藏起来，用户永远没机会去开。
            return canWriteRoot();
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;   // 6.0 以下安装时就授权了
        }
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        // Android 10 及以下还要写权限才能建输出文件
        return Build.VERSION.SDK_INT > Build.VERSION_CODES.Q
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 只刷新卡片显隐，不触发任何申请，可在重建/横竖屏后安全调用 */
    private void updatePermCard() {
        if (permCard != null) {
            permCard.setVisibility(hasAllFiles() ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * 真往外部存储根目录写一个探针目录再删掉。
     * 只有新建成功才算拿到「所有文件访问」——这是权限给不给的唯一硬指标。
     */
    private boolean canWriteRoot() {
        File probe = new File(Environment.getExternalStorageDirectory(), PROBE_DIR);
        try {
            if (probe.isDirectory()) probe.delete();
            if (probe.mkdir()) {
                probe.delete();
                return true;
            }
            // 建不出来时，若同名的东西本来就在（极少数情况），也算能写
            return probe.isDirectory();
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (probe.exists()) probe.delete(); } catch (Throwable ignore) {}
        }
    }

    private void refreshPermState() {
        updatePermCard();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
        }
    }

    /** 申请权限的结果：拿到存储权限后把权限卡片收起来、把目录补建好 */
    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req != REQ_PERM) return;
        updatePermCard();
        if (hasAllFiles()) {
            ensureDirs();
        } else {
            for (int i = 0; i < grants.length; i++) {
                if (grants[i] != PackageManager.PERMISSION_GRANTED) {
                    toast("没给权限的话读不到漫画目录");
                    break;
                }
            }
        }
    }

    private void requestAllFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 依次尝试：本应用的「所有文件访问」页 → 特殊权限里的总列表 →
            // 本应用详情页。有些 ROM（联想等）在应用详情里不显示这一项，
            // 前两个 intent 一般还是能直接落到开关所在的页面。
            if (openSettingsPage(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:" + getPackageName())))) {
                pendingPermCheck = true;
                return;
            }
            if (openSettingsPage(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))) {
                pendingPermCheck = true;
                toast("在列表里找到「漫画转换器」，把开关打开");
                return;
            }
            if (openSettingsPage(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + getPackageName())))) {
                pendingPermCheck = true;
                toast("在「权限」里找到「所有文件访问」并打开");
                return;
            }
            toast("打不开权限页面，去系统设置 → 应用 → 漫画转换器 → 所有文件访问 手动开一下");
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // requestPermissions 是 API 23 才有的
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        } else {
            toast("去系统设置里手动开一下存储权限");
        }
    }

    /** 能打开返回 true，打不开（没有对应 Activity）返回 false */
    private boolean openSettingsPage(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermCard();
        // 转换可能在后台结束或被系统停掉，回到前台时把按钮状态和真实状态对齐
        if (!ConvertService.running && busy) setBusy(false);
        if (hasAllFiles()) {
            if (pendingPermCheck) {          // 刚从权限页回来，且这次真拿到权限了
                pendingPermCheck = false;
                toast("权限拿到了");
            }
            ensureDirs();                    // 刚给了权限，补建目录
        } else if (pendingPermCheck) {
            pendingPermCheck = false;        // 回来了还是没权限，提示去哪开
            toast("还没拿到「所有文件访问」，这台机器在：设置 → 应用 → 漫画转换器 → 权限");
        }
    }

    /** 从系统设置切回来时窗口重新获得焦点，立刻重查一次 */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) updatePermCard();
    }

    // ================= 扫描 =================

    private void doScan() {
        String p0 = inPath.getText().toString().trim();
        if (TextUtils.isEmpty(p0)) {
            p0 = defaultIn();          // 空着就按默认漫画目录来，别拦人
            inPath.setText(p0);
            stIn = p0;
        }
        final String path = p0;
        final File dir = new File(path);
        if (dir.isFile()) {
            // 单张图片：直接当一本书扫
        } else if (!dir.isDirectory()) {
            // 目录没有就建出来，建不出来才是真读不到
            if (!ensureDir(dir)) {
                toast("这个目录不存在，也建不出来");
                appendLog("✗ 读不到这个目录：" + path
                        + (hasAllFiles() ? "" : "（缺「所有文件访问」权限）"));
                return;
            }
            if (dirNoted.add("ok:" + path)) appendLog("建了目录：" + path);
            toast("建好了目录：" + path);
        }
        if (scanBtn != null) scanBtn.setEnabled(false);
        countText.setText("扫描中…");
        final boolean rec = stRec;
        String op = outPath.getText().toString().trim();
        // 输出目录空着时用默认输出目录当排除项，不然输出目录会被当成书扫进来
        final File outDir = new File(TextUtils.isEmpty(op) ? defaultOut() : op);
        new Thread(() -> {
            List<Scanner.Item> found = null;
            String err = null;
            try {
                // 输出目录整个跳过，免得把上次转出来的东西又当书扫一遍
                found = Scanner.scan(dir, rec, outDir);
            } catch (Throwable t) {
                err = t.getMessage() != null && !t.getMessage().isEmpty()
                        ? t.getMessage() : t.getClass().getSimpleName();
            }
            final List<Scanner.Item> foundF = found;
            final String errF = err;
            runOnUiThread(() -> {
                if (errF != null) {
                    // 扫描抛异常时必须把按钮和文案恢复，否则「扫描」永远点不动
                    countText.setText("扫描失败");
                    if (scanBtn != null) scanBtn.setEnabled(true);
                    appendLog("✗ 扫描失败：" + errF);
                    toast("扫描失败：" + errF);
                    return;
                }
                items.clear();
                items.addAll(foundF);
                rebuildList();
                if (scanBtn != null) scanBtn.setEnabled(true);
                appendLog("扫描 " + path + " → " + foundF.size() + " 本");
                if (Scanner.truncated) {
                    appendLog("⚠ 书太多了，只扫到前 5000 本，剩下的没列出来");
                }
                probePasswords(foundF, null);
            });
        }).start();
    }

    /**
     * 后台探测哪些书需要打开密码，需要的话在 UI 上挨个弹框。
     * done 非空时，全部问完后执行（转换前用）。
     */
    private void probePasswords(final List<Scanner.Item> list, final Runnable done) {
        final int seq = ++probeSeq;
        // 快照一份已记住的密码：后台线程不能直接读 UI 线程随时会改的 map
        final Map<String, String> known = new HashMap<>(inputPwds);
        new Thread(() -> {
            final List<Scanner.Item> need = new ArrayList<>();
            for (Scanner.Item it : list) {
                if (it.isFolder || it.file == null) continue;
                if (known.containsKey(it.file.getAbsolutePath())) continue;
                if (EncryptProbe.needsPassword(it.file)) need.add(it);
            }
            runOnUiThread(() -> {
                // 期间又扫了一次或页面已经关了：这次探测作废，别弹出旧结果的框
                if (isFinishing() || isDestroyed()) return;
                if (seq != probeSeq) {
                    if (done != null) probing = false;   // 转换前的检查被打断，放开按钮
                    return;
                }
                promptPasswords(need, 0, done, seq);
            });
        }, "comicconv-probe").start();
    }

    /** 依次询问 need 里每一本书的打开密码 */
    private void promptPasswords(final List<Scanner.Item> need, final int idx,
                                 final Runnable done, final int seq) {
        if (isFinishing() || isDestroyed()) return;
        if (seq != probeSeq) {
            if (done != null) probing = false;
            return;
        }
        if (idx >= need.size()) {
            if (done != null) done.run();
            return;
        }
        final Scanner.Item it = need.get(idx);
        final EditText pwd = new EditText(this);
        pwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView hint = md3.bodySmall("「" + it.name() + "」有打开密码，输入后才能转换（用户密码或权限密码都行）。",
                md3.onSurfaceVariant);
        box.addView(hint);
        box.addView(md3.textField("打开密码", pwd, true));
        Dialog dlg = md3.dialog("需要密码", box,
                "确定", () -> {
                    final String p = pwd.getText().toString();
                    if (p.isEmpty()) {
                        toast("密码不能为空");
                        promptPasswords(need, idx, done, seq);
                        return;
                    }
                    new Thread(() -> {
                        final boolean ok = tryPassword(it, p);
                        runOnUiThread(() -> {
                            if (ok) {
                                // 就算期间又扫了一次，验证过的密码也先记下
                                inputPwds.put(it.file.getAbsolutePath(), p);
                                promptPasswords(need, idx + 1, done, seq);
                            } else if (seq == probeSeq) {
                                toast("密码不对，再试一次");
                                promptPasswords(need, idx, done, seq);
                            }
                        });
                    }, "comicconv-pwcheck").start();
                },
                "跳过", () -> promptPasswords(need, idx + 1, done, seq));
        // 不能按返回键/点外面直接关掉，否则密码没问完转换就被晾着
        dlg.setCancelable(false);
        dlg.setCanceledOnTouchOutside(false);
        dlg.show();
    }

    /** 验证密码能不能真正读到内容（PDF 打开即校验；压缩包要读第一页） */
    private static boolean tryPassword(Scanner.Item it, String pwd) {
        ComicSource s = null;
        try {
            s = Scanner.openSource(it, 300, pwd, pwd);
            s.open();
            if (!Io.isPdf(Io.head(it.file, 8)) && s.pageCount() > 0) {
                s.readPage(0);
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (Exception ignore) {}
        }
    }

    private void rebuildList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        itemBoxes.clear();

        int shown = Math.min(items.size(), MAX_INLINE_ROWS);
        for (int i = 0; i < items.size(); i++) {
            if (i >= shown) {
                itemBoxes.add(null);
                continue;
            }
            final Scanner.Item it = items.get(i);
            CheckBox cb = new CheckBox(this);
            cb.setChecked(it.selected);
            cb.setOnCheckedChangeListener((bv, checked) -> {
                it.selected = checked;
                updateCount();
            });
            LinearLayout row = md3.listItem(cb, it.name(),
                    it.kind + " · " + it.sizeText(), i % 2 == 1);
            row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, md3.dp(3), 0, md3.dp(3));
            row.setLayoutParams(lp);
            listBox.addView(row);
            itemBoxes.add(cb);
        }

        if (items.isEmpty()) {
            TextView t = md3.bodySmall("这里没找到能转换的文件", md3.onSurfaceVariant);
            t.setPadding(md3.dp(4), md3.dp(10), 0, md3.dp(6));
            listBox.addView(t);
        } else if (items.size() > shown) {
            TextView t = md3.bodySmall("还有 " + (items.size() - shown)
                    + " 本没显示出来，太多会卡。点右上角「批量选择」能选到所有书",
                    md3.error);
            t.setPadding(md3.dp(4), md3.dp(10), 0, 0);
            listBox.addView(t);
        }
        updateCount();
    }

    private void updateCount() {
        int sel = 0;
        for (Scanner.Item it : items) if (it.selected) sel++;
        if (countText != null) {
            countText.setText("找到 " + items.size() + " 本，已选 " + sel + " 本");
        }
    }

    private void setAll(boolean v) {
        for (Scanner.Item it : items) it.selected = v;
        for (CheckBox cb : itemBoxes) {
            if (cb != null) cb.setChecked(v);
        }
        updateCount();
    }

    /** ListView 用回收的适配器，几百本也不卡 */
    private final class PickAdapter extends BaseAdapter {
        private final List<Scanner.Item> data;
        private final TextView summary;

        PickAdapter(List<Scanner.Item> data, TextView summary) {
            this.data = data;
            this.summary = summary;
        }

        private void refreshSummary() {
            int sel = 0;
            for (Scanner.Item it : data) if (it.selected) sel++;
            summary.setText("共 " + data.size() + " 本，已选 " + sel + " 本");
        }

        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int p) { return data.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override public View getView(int pos, View convert, ViewGroup parent) {
            Md3.ListRow r;
            if (convert != null && convert.getTag() instanceof Md3.ListRow) {
                r = (Md3.ListRow) convert.getTag();
            } else {
                r = md3.listRow();
                r.root.setTag(r);
            }
            final Scanner.Item it = data.get(pos);
            // 回收前必须先断开旧监听，否则 setChecked 会改到上一个条目的选中状态
            r.box.setOnCheckedChangeListener(null);
            md3.bindListRow(r, it.name() + "  [" + it.kind + "]",
                    it.sizeText(), it.selected, pos % 2 == 1);
            r.box.setOnCheckedChangeListener((bv, checked) -> {
                it.selected = checked;
                refreshSummary();   // 勾选后立刻更新「已选 N 本」
            });
            r.root.setOnClickListener(v -> r.box.setChecked(!r.box.isChecked()));
            return r.root;
        }
    }

    /** 全量挑选弹窗，几百本也不卡 */
    private void showPickDialog() {
        if (items.isEmpty()) {
            toast("先扫描");
            return;
        }
        // 记下进入弹窗前的勾选，取消时原样恢复
        final boolean[] before = new boolean[items.size()];
        int sel = 0;
        for (int i = 0; i < items.size(); i++) {
            before[i] = items.get(i).selected;
            if (before[i]) sel++;
        }

        TextView sub = md3.bodySmall("共 " + items.size() + " 本，已选 " + sel + " 本",
                md3.onSurfaceVariant);
        sub.setPadding(0, 0, 0, md3.dp(8));

        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setBackgroundColor(md3.surfaceContainerHigh);
        lv.setAdapter(new PickAdapter(items, sub));
        lv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, md3.dialogContentMaxH(400)));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(sub);
        box.addView(lv);
        box.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        md3.dialog("选要转的书", box, "确定",
                () -> rebuildList(),
                "取消", () -> {
                    for (int i = 0; i < items.size() && i < before.length; i++) {
                        items.get(i).selected = before[i];
                    }
                    rebuildList();
                }).show();
    }

    private void showLogDialog() {
        ScrollView sv = new ScrollView(this);
        TextView t = md3.bodySmall(log.length() == 0 ? "（还没有记录）" : log.toString(),
                md3.onSurface);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(11);
        t.setTextIsSelectable(true);
        int p = md3.dp(12);
        t.setPadding(p, p, p, p);
        t.setBackground(md3.filled(md3.surfaceContainerLowest, md3.shapeSmall()));
        sv.addView(t);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, md3.dialogContentMaxH(380)));
        md3.dialog("记录", sv, "关闭", null, null, null).show();
    }

    // ================= 转换 =================

    private void doConvert() {
        if (ConvertService.running) {
            toast("已经在转了");
            return;
        }
        if (probing) {
            toast("正在检查密码，稍等");
            return;
        }
        List<Scanner.Item> sel = new ArrayList<>();
        for (Scanner.Item it : items) if (it.selected) sel.add(it);
        if (sel.isEmpty()) {
            toast("一本都没选");
            return;
        }
        String op = outPath.getText().toString().trim();
        if (TextUtils.isEmpty(op)) {
            toast("先填输出目录");
            return;
        }
        File dir = new File(op);
        if (!dir.exists() && !dir.mkdirs()) {
            toast("输出目录创建不了");
            appendLog("✗ 输出目录建不了：" + op);
            return;
        }
        if (!dir.isDirectory() || !dir.canWrite()) {
            toast("输出目录写不进去");
            return;
        }

        Converter.Options opt = new Converter.Options();
        opt.outFormat = outFormat;
        opt.rtl = stRtl;
        opt.overwrite = stOw;
        opt.kindleSafe = stKs;
        opt.author = authorBox.getText().toString().trim();
        opt.pdfUserPassword = pdfUserPwd.getText().toString();
        opt.pdfOwnerPassword = pdfOwnerPwd.getText().toString();
        opt.cbzPassword = cbzPwdOut.getText().toString();
        // 输入密码按每本书单独记，转换时由 ConvertService 逐本取用
        opt.pdfPassword = "";
        opt.zipPassword = "";

        // 先探测选中的书有没有要密码的，缺的当场弹框问，问完再转
        probing = true;
        probePasswords(sel, () -> {
            probing = false;
            continueConvert(sel, dir, opt);
        });
    }

    private void continueConvert(final List<Scanner.Item> sel, final File dir,
                                 final Converter.Options opt) {

        if (outFormat == Converter.OUT_MOBI && !opt.kindleSafe) {
            TextView msg = md3.bodyMedium("MOBI 这格式有点老，一张图超过 127KB 就容易出问题，"
                    + "而漫画页一般都有几百 KB 到 2MB。\n\n"
                    + "按现在的设置，图是原样放进去的，画质最好，"
                    + "但有些老 Kindle 可能打不开这些页。\n\n"
                    + "要是想让老机器一定打得开，勾上「Kindle 兼容模式」，"
                    + "图会被压小一点，画质有损失。\n\n"
                    + "另外亚马逊已经不推 MOBI 了，新 Kindle 都直接看 EPUB，建议还是选 EPUB。",
                    md3.onSurfaceVariant);
            msg.setLineSpacing(md3.dp(4), 1f);
            msg.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            md3.dialog("关于 MOBI", md3.scrollWrap(msg, 360),
                    "还是继续", () -> startConvertWithPwds(sel, dir, opt),
                    "换成 EPUB", () -> selectFormat(Converter.OUT_EPUB)).show();
            return;
        }
        startConvertWithPwds(sel, dir, opt);
    }

    private void startConvertWithPwds(List<Scanner.Item> sel, File dir,
                                      Converter.Options opt) {
        ConvertService.passwords = new HashMap<>(inputPwds);
        startConvert(sel, dir, opt);
    }

    private void startConvert(List<Scanner.Item> sel, File dir, Converter.Options opt) {
        savePrefs();
        log.setLength(0);
        appendLog("转成 " + Converter.nameOf(opt.outFormat)
                + "，放到 " + dir.getAbsolutePath());
        appendLog("一共 " + sel.size() + " 本，开始");

        ConvertService.pending = sel;
        ConvertService.outDir = dir;
        ConvertService.options = opt;
        Intent i = new Intent(this, ConvertService.class);
        i.setAction(ConvertService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        setBusy(true);
        if (statusText != null) statusText.setTextColor(md3.onSurfaceVariant);
        if (pageBar != null) pageBar.setFraction(0f);
    }

    private void doCancel() {
        Intent i = new Intent(this, ConvertService.class);
        i.setAction(ConvertService.ACTION_CANCEL);
        startService(i);
        ConvertService.cancelFlag.set(true);
        appendLog("已经取消了，等手上这页写完");
        if (cancelBtn != null) cancelBtn.setEnabled(false);
    }

    private void setBusy(boolean b) {
        busy = b;
        if (convertBtn != null) {
            convertBtn.setEnabled(!b);
            convertBtn.setAlpha(b ? 0.5f : 1f);
        }
        if (cancelBtn != null) {
            cancelBtn.setEnabled(b);
            cancelBtn.setAlpha(b ? 1f : 0.45f);
        }
        if (scanBtn != null) scanBtn.setEnabled(!b);
    }

    // ================= 杂项 =================

    private void appendLog(String s) {
        log.append(s).append('\n');
        if (log.length() > 200000) log.delete(0, log.length() - 150000);
        renderLogTail();
    }

    private void renderLogTail() {
        if (logText == null) return;
        String[] lines = log.toString().split("\n");
        int from = Math.max(0, lines.length - LOG_TAIL_LINES);
        StringBuilder tail = new StringBuilder();
        if (from > 0) {
            tail.append("…（前面还有 ").append(from).append(" 行，点「查看全部」看）\n");
        }
        for (int i = from; i < lines.length; i++) tail.append(lines[i]).append('\n');
        logText.setText(tail.toString().trim());
    }

    private void toast(String s) {
        if (rootView != null) md3.snackbar(rootView, s);
    }

    /** 漫画目录默认 /storage/emulated/0/漫画 */
    static String defaultIn() {
        return new File(Environment.getExternalStorageDirectory(), "漫画").getAbsolutePath();
    }

    /** 输出目录默认 /storage/emulated/0/漫画/Comicconv（放在漫画目录里面） */
    static String defaultOut() {
        return new File(defaultIn(), "Comicconv").getAbsolutePath();
    }

    /** 目录不存在就建出来；建不出来（没权限之类）返回 false */
    static boolean ensureDir(File d) {
        if (d == null) return false;
        if (d.isDirectory()) return true;
        try {
            if (d.mkdirs() && d.isDirectory()) return true;
        } catch (Throwable ignore) {}
        return d.isDirectory();
    }

    /** 已经报过建不了/建好了的路径，避免 onResume 反复刷同一条 */
    private final java.util.Set<String> dirNoted = new java.util.HashSet<>();
    /** 刚跳去过权限页，回来要判断到底给没给 */
    private boolean pendingPermCheck;

    /** 把界面上这两个目录补出来，缺一个建一个 */
    private void ensureDirs() {
        ensureOneDir(stIn);
        ensureOneDir(stOut);
    }

    /** 已经有了就什么都不做，只有真建了或者真建不了才写日志，且各写一次 */
    private void ensureOneDir(String path) {
        if (TextUtils.isEmpty(path)) return;
        File d = new File(path);
        if (d.exists()) return;                          // 目录或单张图片文件，本来就有，别刷屏
        if (ensureDir(d)) {
            if (dirNoted.add("ok:" + path)) appendLog("建了目录：" + path);
        } else {
            if (dirNoted.add("fail:" + path)) {
                appendLog("✗ 建不了目录：" + path
                        + (hasAllFiles() ? "" : "（缺「所有文件访问」权限）"));
            }
        }
    }

    /** 只读偏好到状态字段，界面由 buildUi 按这些值初始化 */
    private void loadPrefs() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        stIn = p.getString("in", defaultIn());
        // 存过什么就用什么，只有从没设置过（或存成空）才落到默认目录。
        // 以前这里按「值等于旧默认」去迁移，结果用户手动把输出目录设成
        // /storage/emulated/0/Comicconv（v2.2 的默认值）时，每次启动都会被
        // 改成新默认值——用户自己的选择被覆盖了。默认值只对没设置过的人生效。
        stOut = p.getString("out", defaultOut());
        if (stOut == null || stOut.trim().isEmpty()) stOut = defaultOut();
        stAuthor = p.getString("author", "");
        outFormat = p.getInt("fmt", 0);
        if (outFormat < 0 || outFormat >= FMT_NAMES.length) outFormat = 0;
        stRec = p.getBoolean("rec", true);
        stRtl = p.getBoolean("rtl", true);
        stOw = p.getBoolean("ow", false);
        stKs = p.getBoolean("ks", false);
    }

    private void savePrefs() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("in", inPath.getText().toString())
                .putString("out", outPath.getText().toString())
                .putString("author", authorBox.getText().toString())
                .putInt("fmt", outFormat)
                .putBoolean("rec", stRec)
                .putBoolean("rtl", stRtl)
                .putBoolean("ow", stOw)
                .putBoolean("ks", stKs)
                .apply();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(receiver); } catch (Exception ignore) {}
        try { if (installReceiver != null) unregisterReceiver(installReceiver); } catch (Exception ignore) {}
        super.onDestroy();
    }
}
