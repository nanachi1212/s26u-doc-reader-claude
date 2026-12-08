package app.docreader;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Menu;
import android.view.MenuItem;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** CHM／EPUB／TXT／Markdown：解開成網頁後用 WebView 顯示，提供目錄、搜尋、上下章、字級與閱讀進度。 */
public class BookActivity extends AppCompatActivity {
    private static final int TOC = 1, SEARCH = 2, NEXT_HIT = 3, PREV = 4, NEXT = 5, BIGGER = 6, SMALLER = 7;

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private WebView web;
    private Book book;
    private File dir;
    private String name, findText;
    private int restoreY;
    private boolean busy;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("reader", MODE_PRIVATE);
        name = getIntent().getStringExtra("name");
        String kind = getIntent().getStringExtra("kind");
        setTitle(name);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setAllowFileAccess(true); // 只讀本 App 暫存資料夾裡解開的網頁；App 沒有網路權限
        s.setJavaScriptEnabled("chm".equals(kind)); // 有些 CHM 靠腳本展開內容
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setTextZoom(prefs.getInt("zoom", 100));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException ignored) {
                    Toast.makeText(BookActivity.this, "無法開啟這個連結", Toast.LENGTH_SHORT).show();
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (restoreY > 0) {
                    int y = restoreY;
                    restoreY = 0;
                    v.postDelayed(() -> v.scrollTo(0, y), 400);
                }
                if (findText != null) v.findAllAsync(findText);
            }
        });
        web.setFindListener((active, count, done) -> {
            if (done && findText != null && getSupportActionBar() != null)
                getSupportActionBar().setSubtitle(count == 0 ? "找不到「" + findText + "」" : "「" + findText + "」第 " + (active + 1) + "／" + count + " 處");
        });
        FrameLayout box = new FrameLayout(this);
        box.addView(web);
        MainActivity.padBottom(box);
        setContentView(box);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (web.canGoBack()) web.goBack();
                else finish();
            }
        });

        setSubtitle("開啟中…");
        Uri uri = getIntent().getData();
        dir = new File(getCacheDir(), "book_" + System.nanoTime());
        bg.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Book b = Book.open(kind, in, dir);
                ui(() -> show(b));
            } catch (Throwable e) { // 含記憶體不足，避免背景執行緒默默掛掉
                ui(() -> {
                    Toast.makeText(this, "開不了：" + e.getMessage(), Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        });
    }

    private void show(Book b) {
        book = b;
        web.getSettings().setDefaultTextEncodingName(b.webEncoding());
        if (b.title != null && !b.title.isEmpty()) setTitle(b.title);
        setSubtitle(b.failed > 0 ? b.failed + " 個內部檔案解不開，部分頁面可能空白" : null);
        invalidateOptionsMenu();
        String page = prefs.getString("page:" + name, null);
        if (page != null && b.file(page) != null && b.file(page).isFile()) {
            restoreY = prefs.getInt("y:" + name, 0);
            load(page);
        } else {
            load(b.home);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        String cur = current();
        if (cur != null) prefs.edit().putString("page:" + name, cur).putInt("y:" + name, web.getScrollY()).apply();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdownNow();
        web.destroy();
        if (dir != null) new Thread(() -> Book.deleteTree(dir)).start();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        if (book == null) return true;
        if (!book.toc.isEmpty())
            menu.add(0, TOC, 0, "目錄").setIcon(android.R.drawable.ic_menu_agenda).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        menu.add(0, SEARCH, 0, "搜尋").setIcon(android.R.drawable.ic_menu_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        menu.add(0, NEXT_HIT, 0, "下一處");
        if (book.spine.size() > 1) {
            menu.add(0, PREV, 0, "上一章");
            menu.add(0, NEXT, 0, "下一章");
        }
        menu.add(0, BIGGER, 0, "字放大");
        menu.add(0, SMALLER, 0, "字縮小");
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case TOC: showToc(); return true;
            case SEARCH: askSearch(); return true;
            case NEXT_HIT:
                if (findText == null) askSearch();
                else web.findNext(true);
                return true;
            case PREV: case NEXT: {
                String cur = current(), to = cur == null ? null : book.neighbor(cur, item.getItemId() == NEXT ? 1 : -1);
                if (to == null) Toast.makeText(this, item.getItemId() == NEXT ? "已經是最後一章" : "已經是第一章", Toast.LENGTH_SHORT).show();
                else load(to);
                return true;
            }
            case BIGGER: case SMALLER: {
                int z = web.getSettings().getTextZoom() + (item.getItemId() == BIGGER ? 10 : -10);
                z = Math.max(50, Math.min(300, z));
                web.getSettings().setTextZoom(z);
                prefs.edit().putInt("zoom", z).apply();
                Toast.makeText(this, "字級 " + z + "%", Toast.LENGTH_SHORT).show();
                return true;
            }
            default: return super.onOptionsItemSelected(item);
        }
    }

    private void showToc() {
        String cur = current();
        String[] names = new String[book.toc.size()];
        int at = -1;
        for (int i = 0; i < names.length; i++) {
            Book.Toc t = book.toc.get(i);
            StringBuilder sb = new StringBuilder();
            for (int d = 0; d < t.depth; d++) sb.append("　　");
            names[i] = sb.append(t.name).toString();
            if (at < 0 && cur != null && t.path != null && Book.stripAnchor(t.path).equals(Book.stripAnchor(cur))) at = i;
        }
        AlertDialog d = new AlertDialog.Builder(this).setTitle("目錄").setItems(names, (dlg, i) -> {
            String p = book.toc.get(i).path;
            if (p != null) load(p);
        }).setNegativeButton("關閉", null).show();
        ListView lv = d.getListView();
        if (at > 0 && lv != null) lv.setSelection(at);
    }

    private void askSearch() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine();
        if (findText != null) input.setText(findText);
        boolean onePage = book.spine.size() <= 1;
        new AlertDialog.Builder(this).setTitle(onePage ? "在文件中搜尋" : "全書搜尋").setView(input)
                .setPositiveButton("搜尋", (d, w) -> {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) return;
                    findText = q;
                    if (onePage) web.findAllAsync(q);
                    else searchAll(q);
                })
                .setNeutralButton("只搜本頁", (d, w) -> {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) return;
                    findText = q;
                    web.findAllAsync(q);
                })
                .setNegativeButton("取消", null).show();
        input.requestFocus();
    }

    private void searchAll(String q) {
        if (busy) return;
        busy = true;
        setSubtitle("搜尋「" + q + "」中…");
        bg.execute(() -> {
            try {
                List<Book.Hit> hits = book.search(q);
                ui(() -> {
                    busy = false;
                    setSubtitle(null);
                    showHits(q, hits);
                });
            } catch (Throwable e) {
                ui(() -> {
                    busy = false;
                    setSubtitle("搜尋失敗：" + e.getMessage());
                });
            }
        });
    }

    private void showHits(String q, List<Book.Hit> hits) {
        if (hits.isEmpty()) {
            Toast.makeText(this, "全書找不到「" + q + "」", Toast.LENGTH_LONG).show();
            return;
        }
        String[] rows = new String[hits.size()];
        for (int i = 0; i < rows.length; i++) rows[i] = hits.get(i).title + "\n" + hits.get(i).snippet;
        String title = "找到 " + hits.size() + " 頁" + (hits.size() >= Book.MAX_HITS ? "（只列前 " + Book.MAX_HITS + " 頁）" : "");
        new AlertDialog.Builder(this).setTitle(title)
                .setItems(rows, (d, i) -> load(hits.get(i).path))
                .setNegativeButton("關閉", null).show();
    }

    private void load(String path) {
        String p = Book.stripAnchor(path);
        web.loadUrl(Uri.fromFile(new File(book.dir, p)) + path.substring(p.length()));
    }

    /** 目前顯示的頁面在書裡的相對路徑。 */
    private String current() {
        if (book == null || web.getUrl() == null) return null;
        String fp = Uri.parse(web.getUrl()).getPath(), root = book.dir.getAbsolutePath() + "/";
        return fp != null && fp.startsWith(root) ? fp.substring(root.length()) : null;
    }

    private void setSubtitle(String s) {
        if (getSupportActionBar() != null) getSupportActionBar().setSubtitle(s);
    }

    private void ui(Runnable r) {
        runOnUiThread(() -> {
            if (!isDestroyed()) r.run();
        });
    }
}
