package app.docreader;

import android.os.Build;
import android.os.Bundle;
import android.os.ext.SdkExtensions;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.pdf.viewer.fragment.PdfViewerFragment;

/** PDF：用 Google 的 PdfViewerFragment，內建縮放、全文搜尋與選字。 */
public class PdfActivity extends AppCompatActivity {
    private static final String TAG = "pdf";

    /** 需要公開的具名類別，系統才能在重建畫面時還原它。 */
    public static class Viewer extends PdfViewerFragment {
        @Override
        public void onLoadDocumentError(Throwable error) {
            super.onLoadDocumentError(error);
            if (getActivity() != null)
                Toast.makeText(getActivity(), "PDF 開不了：" + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private Viewer viewer;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < 13) {
            Toast.makeText(this, "看 PDF 需要 Android 15 以上", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        setTitle(getIntent().getStringExtra("name"));
        FrameLayout box = new FrameLayout(this);
        box.setId(R.id.pdf_box);
        MainActivity.padBottom(box);
        setContentView(box);
        viewer = (Viewer) getSupportFragmentManager().findFragmentByTag(TAG);
        if (viewer == null) {
            viewer = new Viewer();
            getSupportFragmentManager().beginTransaction().replace(R.id.pdf_box, viewer, TAG).commitNow();
            viewer.setDocumentUri(getIntent().getData());
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, 1, 0, "搜尋").setIcon(android.R.drawable.ic_menu_search)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == 1) {
            viewer.setTextSearchActive(!viewer.isTextSearchActive());
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
