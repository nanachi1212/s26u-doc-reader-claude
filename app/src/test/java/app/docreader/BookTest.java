package app.docreader;

import static org.junit.Assert.*;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class BookTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Book open(String kind, InputStream in) throws Exception {
        return Book.open(kind, in, new File(tmp.getRoot(), "book"));
    }

    private Book openResource(String kind, String name) throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name)) {
            assertNotNull("缺測試檔 " + name, in);
            return open(kind, in);
        }
    }

    private static String toc(Book b) {
        StringBuilder sb = new StringBuilder();
        for (Book.Toc t : b.toc) sb.append(t.depth).append(':').append(t.name).append('=').append(t.path).append('\n');
        return sb.toString();
    }

    // ---------- CHM ----------

    private void checkChm(String file, String word, String charset) throws Exception {
        Book b = openResource("chm", file);
        assertEquals(charset, b.webEncoding());
        assertEquals(0, b.failed);
        assertTrue(b.title, b.title.startsWith("測試書籍") || b.title.startsWith("测试书籍"));
        assertEquals("index.htm", b.home);
        assertEquals(toc(b), 2, b.toc.size());
        assertEquals("章節/中文 頁面.htm", b.toc.get(1).path);
        assertEquals(1, b.toc.get(1).depth);
        assertTrue(b.file(b.toc.get(1).path).isFile());

        List<Book.Hit> hits = b.search(word);
        assertEquals(1, hits.size());
        assertEquals("章節/中文 頁面.htm", hits.get(0).path);
        assertTrue(hits.get(0).snippet, hits.get(0).snippet.contains(word));
        assertTrue(b.search("只有腳本").isEmpty());
        assertTrue(b.search("只有樣式").isEmpty());
        assertEquals("章節/中文 頁面.htm", b.neighbor("index.htm#back", 1));
        assertNull(b.neighbor("index.htm", -1));
    }

    @Test public void chmBig5() throws Exception { checkChm("big5.chm", "電腦", "big5"); }
    @Test public void chmUtf8() throws Exception { checkChm("utf8.chm", "电脑", "UTF-8"); }
    @Test public void chmLzxGbk() throws Exception { checkChm("lzx_gbk.chm", "电脑", "gb18030"); }

    /** 本機真實大型 CHM（LZX 壓縮）：D:\QQDOC\rules.chm，不存在就略過。 */
    @Test public void chmRealRules() throws Exception {
        File f = new File("D:\\QQDOC\\rules.chm");
        Assume.assumeTrue(f.isFile());
        long t0 = System.currentTimeMillis();
        Book b;
        try (InputStream in = new FileInputStream(f)) { b = open("chm", in); }
        long t1 = System.currentTimeMillis();
        assertEquals("解不開的檔案數", 0, b.failed);
        assertTrue(b.file(b.home).isFile());
        assertFalse(b.toc.isEmpty());
        Book.Toc first = null;
        for (Book.Toc t : b.toc) if (t.path != null && t.name.length() >= 2) { first = t; break; }
        assertNotNull(first);
        String word = first.name.substring(0, 2);
        List<Book.Hit> hits = b.search(word);
        long t2 = System.currentTimeMillis();
        assertFalse("搜尋「" + word + "」應有結果", hits.isEmpty());
        System.out.printf("rules.chm：%s，編碼 %s，%d 個目錄項目，%d 頁，解壓 %d ms，搜尋「%s」%d 筆 %d ms%n",
                b.title, b.charset, b.toc.size(), b.pages().size(), t1 - t0, word, hits.size(), t2 - t1);
    }

    // ---------- EPUB ----------

    private static byte[] zip(String... nameThenContent) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            for (int i = 0; i < nameThenContent.length; i += 2) {
                z.putNextEntry(new ZipEntry(nameThenContent[i]));
                z.write(nameThenContent[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return bo.toByteArray();
    }

    private static final String CONTAINER = "<?xml version=\"1.0\"?><container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
            + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>";
    private static final String CH1 = "<?xml version=\"1.0\" encoding=\"utf-8\"?><html xmlns=\"http://www.w3.org/1999/xhtml\">"
            + "<head><title>第一章</title></head><body><h1 id=\"s1\">第一章 出發</h1><p>她拿起&nbsp;地圖。</p></body></html>";
    private static final String CH2 = "<?xml version=\"1.0\" encoding=\"utf-8\"?><html xmlns=\"http://www.w3.org/1999/xhtml\">"
            + "<head><title>第二章</title></head><body><p>門後藏著一把鑰匙。</p></body></html>";
    private static final String NCX = "<ncx><docTitle><text>書名</text></docTitle><navMap>"
            + "<navPoint id=\"a\"><navLabel><text>第一章 出發</text></navLabel><content src=\"text/ch1.xhtml#s1\"/>"
            + "<navPoint id=\"b\"><navLabel><text>第二章</text></navLabel><content src=\"text/ch%202.xhtml\"/></navPoint>"
            + "</navPoint></navMap></ncx>";

    private static String opf(boolean withNav) {
        return "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\"><metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>測試 EPUB</dc:title></metadata><manifest>"
                + (withNav ? "<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>" : "")
                + "<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>"
                + "<item media-type=\"application/xhtml+xml\" href=\"text/ch1.xhtml\" id=\"c1\"/>"
                + "<item id=\"c2\" href=\"text/ch%202.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine toc=\"ncx\"><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine></package>";
    }

    private void checkEpub(Book b) throws Exception {
        assertEquals("測試 EPUB", b.title);
        assertEquals(List.of("OEBPS/text/ch1.xhtml", "OEBPS/text/ch 2.xhtml"), b.spine);
        assertEquals("OEBPS/text/ch1.xhtml", b.home);
        assertEquals(toc(b), "0:第一章 出發=OEBPS/text/ch1.xhtml#s1\n1:第二章=OEBPS/text/ch 2.xhtml\n", toc(b));
        List<Book.Hit> hits = b.search("鑰匙");
        assertEquals(1, hits.size());
        assertEquals("OEBPS/text/ch 2.xhtml", hits.get(0).path);
        assertEquals("第二章", hits.get(0).title);
        assertEquals(1, b.search("拿起 地圖").size()); // &nbsp; 視為空白
        assertEquals("OEBPS/text/ch 2.xhtml", b.neighbor("OEBPS/text/ch1.xhtml#s1", 1));
        assertNull(b.neighbor("OEBPS/text/ch 2.xhtml", 1));
    }

    @Test public void epub3Nav() throws Exception {
        String nav = "<html xmlns:epub=\"http://www.idpf.org/2007/ops\"><body>"
                + "<nav epub:type=\"landmarks\"><ol><li><a href=\"text/ch1.xhtml\">封面</a></li></ol></nav>"
                + "<nav epub:type=\"toc\"><ol><li><a href=\"text/ch1.xhtml#s1\">第一章 <span>出發</span></a>"
                + "<ol><li><a href=\"text/ch%202.xhtml\">第二章</a></li></ol></li></ol></nav></body></html>";
        checkEpub(open("epub", new ByteArrayInputStream(zip("mimetype", "application/epub+zip",
                "META-INF/container.xml", CONTAINER, "OEBPS/content.opf", opf(true), "OEBPS/nav.xhtml", nav,
                "OEBPS/toc.ncx", NCX, "OEBPS/text/ch1.xhtml", CH1, "OEBPS/text/ch 2.xhtml", CH2))));
    }

    @Test public void epub2Ncx() throws Exception {
        checkEpub(open("epub", new ByteArrayInputStream(zip("mimetype", "application/epub+zip",
                "META-INF/container.xml", CONTAINER, "OEBPS/content.opf", opf(false),
                "OEBPS/toc.ncx", NCX, "OEBPS/text/ch1.xhtml", CH1, "OEBPS/text/ch 2.xhtml", CH2))));
    }

    @Test public void epubZipSlipIgnored() throws Exception {
        open("epub", new ByteArrayInputStream(zip("META-INF/container.xml", CONTAINER, "OEBPS/content.opf", opf(false),
                "OEBPS/toc.ncx", NCX, "OEBPS/text/ch1.xhtml", CH1, "OEBPS/text/ch 2.xhtml", CH2, "../evil.txt", "x")));
        assertFalse(new File(tmp.getRoot(), "evil.txt").exists());
    }

    // ---------- TXT／Markdown ----------

    private static final String NOVEL = "書名\n第一章 開始\n她打開電腦。\n\n第二十三章 結束\n說話的人走了。\n";

    private void checkTxt(byte[] bytes, String expectText) throws Exception {
        Book b = open("txt", new ByteArrayInputStream(bytes));
        assertEquals(toc(b), "0:第一章 開始=index.html#c1\n0:第二十三章 結束=index.html#c2\n", toc(b));
        String html = new String(Files.readAllBytes(b.file("index.html").toPath()), StandardCharsets.UTF_8);
        assertTrue(html.contains(expectText));
        assertEquals(1, b.search(expectText).size());
    }

    @Test public void txtUtf8() throws Exception { checkTxt(NOVEL.getBytes(StandardCharsets.UTF_8), "打開電腦"); }
    @Test public void txtBig5() throws Exception { checkTxt(NOVEL.getBytes(Charset.forName("x-windows-950")), "打開電腦"); }

    @Test public void txtGbk() throws Exception {
        String s = "第一章 开始\n这是一个简体中文的测试，她打开电脑。\n第二十三章 结束\n说话的人走了。\n";
        assertEquals(s, Book.decodeGuess(s.getBytes("GBK")));
        Book b = open("txt", new ByteArrayInputStream(s.getBytes("GBK")));
        assertEquals(2, b.toc.size());
        assertEquals(1, b.search("打开电脑").size());
    }

    @Test public void txtEscapesHtml() throws Exception {
        Book b = open("txt", new ByteArrayInputStream("a <script>x</script> & b".getBytes(StandardCharsets.UTF_8)));
        String html = new String(Files.readAllBytes(b.file("index.html").toPath()), StandardCharsets.UTF_8);
        assertTrue(html.contains("a &lt;script&gt;x&lt;/script&gt; &amp; b"));
    }

    @Test public void markdown() throws Exception {
        String md = "# 標題\n\n一段 **粗體**。\n\n## 小節 A\n\n|欄1|欄2|\n|-|-|\n|甲|乙|\n\n### 更小\n\n## 小節 B\n";
        Book b = open("md", new ByteArrayInputStream(md.getBytes(StandardCharsets.UTF_8)));
        String html = new String(Files.readAllBytes(b.file("index.html").toPath()), StandardCharsets.UTF_8);
        assertTrue(html.contains("<strong>粗體</strong>"));
        assertTrue(html.contains("<table>"));
        assertEquals(4, b.toc.size());
        assertEquals("標題", b.toc.get(0).name);
        assertEquals(0, b.toc.get(0).depth);
        assertEquals(1, b.toc.get(1).depth);
        assertEquals(2, b.toc.get(2).depth);
        assertTrue(b.toc.get(1).path.startsWith("index.html#"));
        String anchor = b.toc.get(1).path.substring("index.html#".length());
        assertTrue(html.contains("id=\"" + anchor + "\""));
    }

    // ---------- 小工具 ----------

    @Test public void kind() {
        assertEquals("pdf", Book.kind("a.PDF", null));
        assertEquals("chm", Book.kind("說明.chm", "*/*"));
        assertEquals("chm", Book.kind(null, "application/vnd.ms-htmlhelp"));
        assertEquals("epub", Book.kind("x", "application/epub+zip"));
        assertEquals("md", Book.kind("README.markdown", null));
        assertEquals("txt", Book.kind("小說.txt", "application/octet-stream"));
        assertNull(Book.kind("a.docx", null));
    }

    @Test public void resolve() {
        assertEquals("OEBPS/img/x y.png#f", Book.resolve("OEBPS/text/a.xhtml", "../img/x%20y.png#f"));
        assertEquals("OEBPS/text/a.xhtml#n", Book.resolve("OEBPS/text/a.xhtml", "#n"));
        assertEquals("a+b.htm", Book.resolve("", "/a+b.htm"));
        assertEquals("dir/p.htm", Book.chmPath("ms-its:book.chm::/dir\\p.htm"));
        assertNull(Book.chmPath("http://example.com"));
    }
}
