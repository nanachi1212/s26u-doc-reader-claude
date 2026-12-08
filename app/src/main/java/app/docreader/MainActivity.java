package app.docreader;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/** 首頁：選檔案；也負責接別的 App（例如檔案管理）傳來的「開啟檔案」，再轉給對應的閱讀畫面。 */
public class MainActivity extends AppCompatActivity {
    private static final int PICK = 1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        if (Intent.ACTION_VIEW.equals(in.getAction()) && in.getData() != null) {
            open(this, in.getData(), in.getType());
            finish();
            return;
        }

        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(pad, pad, pad, pad);
        TextView tip = new TextView(this);
        tip.setText("支援 PDF、CHM、EPUB、TXT、Markdown\n\n也可以在檔案管理裡點檔案，選「文件閱讀器」開啟。");
        tip.setTextSize(17);
        tip.setGravity(Gravity.CENTER);
        Button pick = new Button(this);
        pick.setText("選擇檔案");
        pick.setTextSize(18);
        pick.setOnClickListener(v -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK));
        box.addView(tip);
        box.addView(pick, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        ((LinearLayout.LayoutParams) pick.getLayoutParams()).topMargin = pad;
        setContentView(box);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK && res == RESULT_OK && data != null && data.getData() != null) open(this, data.getData(), null);
    }

    static void open(Activity a, Uri uri, String mime) {
        String name = displayName(a, uri);
        String kind = Book.kind(name, mime != null ? mime : a.getContentResolver().getType(uri));
        if (kind == null) {
            Toast.makeText(a, "只支援 PDF、CHM、EPUB、TXT、Markdown", Toast.LENGTH_LONG).show();
            return;
        }
        Class<?> screen = kind.equals("pdf") ? PdfActivity.class : BookActivity.class;
        a.startActivity(new Intent(a, screen).setData(uri)
                .putExtra("kind", kind).putExtra("name", name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    /** Android 15 起畫面會延伸到底部導覽列下面，內容往上讓出導覽列與鍵盤的高度。 */
    static void padBottom(View v) {
        v.setOnApplyWindowInsetsListener((view, ins) -> {
            int b = ins.getInsets(WindowInsets.Type.navigationBars() | WindowInsets.Type.ime()).bottom;
            view.setPadding(0, 0, 0, b);
            return ins;
        });
    }

    static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && cur.getString(0) != null) return cur.getString(0);
        } catch (Exception ignored) {
            // 有些來源不支援查詢檔名，改用網址最後一段
        }
        String last = uri.getLastPathSegment();
        return last == null ? "文件" : last.substring(last.lastIndexOf('/') + 1);
    }
}
