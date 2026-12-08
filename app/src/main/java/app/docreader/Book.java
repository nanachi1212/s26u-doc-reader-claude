package app.docreader;

import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.heading.anchor.HeadingAnchorExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jchmlib.ChmCollectFilesEnumerator;
import org.jchmlib.ChmFile;
import org.jchmlib.ChmUnitInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * CHM／EPUB／TXT／Markdown 共用的「書」：全部轉成資料夾裡的網頁，交給 WebView 顯示。
 * 提供目錄、閱讀順序（上下章）、全文搜尋。純 Java，可在 JVM 單元測試。
 */
final class Book {
    static final class Toc {
        final String name, path; // path 可能為 null（只是分類標題），可能帶 #錨點
        final int depth;
        Toc(String name, String path, int depth) { this.name = name; this.path = path; this.depth = depth; }
    }

    static final class Hit {
        final String path, title, snippet;
        Hit(String path, String title, String snippet) { this.path = path; this.title = title; this.snippet = snippet; }
    }

    static final int MAX_HITS = 300;

    final File dir;
    Charset charset = StandardCharsets.UTF_8;
    String title, home;
    List<Toc> toc = Collections.emptyList();
    List<String> spine = new ArrayList<>(); // 閱讀順序（不含錨點）
    int failed; // 解不開的檔案數

    private Book(File dir) { this.dir = dir; }

    /** 依檔名或 MIME 判斷格式：pdf、chm、epub、md、txt；都不是就回傳 null。 */
    static String kind(String name, String mime) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (n.endsWith(".pdf") || m.equals("application/pdf")) return "pdf";
        if (n.endsWith(".chm") || m.contains("htmlhelp") || m.contains("chm")) return "chm";
        if (n.endsWith(".epub") || m.equals("application/epub+zip")) return "epub";
        if (n.endsWith(".md") || n.endsWith(".markdown") || m.contains("markdown")) return "md";
        if (n.endsWith(".txt") || m.equals("text/plain")) return "txt";
        return null;
    }

    /** 把檔案解到 dir（先清空）並整理成一本書。kind 為 chm／epub／txt／md。 */
    static Book open(String kind, InputStream in, File dir) throws Exception {
        deleteTree(dir);
        if (!dir.mkdirs()) throw new IOException("無法建立暫存資料夾");
        Book b = new Book(dir);
        switch (kind) {
            case "chm": b.loadChm(in); break;
            case "epub": b.loadEpub(in); break;
            case "txt": b.loadText(in, false); break;
            case "md": b.loadText(in, true); break;
            default: throw new IOException("不支援的格式：" + kind);
        }
        if (b.spine.isEmpty()) for (File f : b.pages()) b.spine.add(b.rel(f));
        if (b.home == null && !b.spine.isEmpty()) b.home = b.spine.get(0);
        if (b.home == null) throw new IOException("檔案裡找不到可顯示的頁面");
        return b;
    }

    // ---------------- CHM ----------------

    private void loadChm(InputStream in) throws Exception {
        String root = dir.getCanonicalPath() + File.separator;
        File src = new File(dir.getParentFile(), dir.getName() + ".chm"); // jchmlib 需要可隨機讀取的檔案
        Files.copy(in, src.toPath(), StandardCopyOption.REPLACE_EXISTING);
        ChmFile chm = new ChmFile(src.getPath());
        String contents = null, topic = null, t = null;
        try {
            // 先讀 #SYSTEM：決定整本書的編碼（舊式非 UTF-8 檔名也要靠它轉回）
            int lcid = 0;
            ChmUnitInfo sys = chm.resolveObject("/#SYSTEM");
            byte[] sd = sys == null ? null : bytes(chm, sys);
            if (sd != null && sd.length > 4) {
                ByteBuffer bb = ByteBuffer.wrap(sd).order(ByteOrder.LITTLE_ENDIAN);
                bb.position(4); // 版本號
                while (bb.remaining() >= 4) {
                    int code = bb.getShort() & 0xffff, len = bb.getShort() & 0xffff;
                    if (len > bb.remaining()) break;
                    byte[] d = new byte[len];
                    bb.get(d);
                    if (code == 4 && len >= 4) lcid = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    else if (code == 0) contents = cstr(d);
                    else if (code == 2) topic = cstr(d);
                    else if (code == 3) t = cstr(d);
                }
            }
            charset = charsetFor(lcid);

            ChmCollectFilesEnumerator all = new ChmCollectFilesEnumerator();
            // 不用 CHM_ENUMERATE_ALL：它會濾掉 jchmlib 標成「中繼資料」的 .hhc／.hhk 目錄檔
            chm.enumerate(ChmFile.CHM_ENUMERATE_NORMAL | ChmFile.CHM_ENUMERATE_META | ChmFile.CHM_ENUMERATE_SPECIAL, all);
            for (ChmUnitInfo u : all.files) {
                String n = u.latin1 ? recode(u.getPath()) : u.getPath();
                if (!n.startsWith("/") || n.endsWith("/")) continue; // 略過 ::DataSpace 內部資料與資料夾
                File f = new File(dir, n.substring(1));
                if (!f.getCanonicalPath().startsWith(root)) continue; // 防止 ../ 跳出暫存資料夾
                byte[] d = bytes(chm, u);
                if (d == null) { failed++; continue; }
                f.getParentFile().mkdirs();
                Files.write(f.toPath(), d);
            }
        } finally {
            chm.close();
            src.delete();
        }
        if (t != null && !t.isEmpty()) title = recode(t);

        File hhc = contents == null ? null : file(chmPath(recode(contents)));
        if (hhc == null || !hhc.isFile()) hhc = firstWithExt(dir, ".hhc");
        if (hhc != null) toc = parseHhc(decode(Files.readAllBytes(hhc.toPath())));
        if (topic != null && !topic.isEmpty()) home = chmPath(recode(topic));
        if (home == null) for (Toc e : toc) if (e.path != null) { home = e.path; break; }

        Set<String> order = new LinkedHashSet<>();
        for (Toc e : toc) {
            if (e.path == null) continue;
            String p = stripAnchor(e.path);
            File f = file(p);
            if (f != null && f.isFile()) order.add(p);
        }
        spine.addAll(order);
    }

    /** 取出 CHM 內一個檔案的內容；讀不完整時回傳 null。 */
    private static byte[] bytes(ChmFile chm, ChmUnitInfo u) {
        if (u.getLength() == 0) return new byte[0];
        ByteBuffer b = chm.retrieveObject(u);
        if (b == null || b.remaining() != u.getLength()) return null;
        byte[] d = new byte[b.remaining()];
        b.get(d);
        return d;
    }

    /** #SYSTEM 裡的字串是舊式編碼，先當 Latin-1 讀進來，知道編碼後再轉回。 */
    private String recode(String latin1) {
        return new String(latin1.getBytes(StandardCharsets.ISO_8859_1), charset);
    }

    static List<Toc> parseHhc(String hhc) {
        List<Toc> out = new ArrayList<>();
        int depth = 0;
        Matcher m = Pattern.compile("(?is)<ul\\b|</ul\\s*>|<object\\b[^>]*>(.*?)</object\\s*>").matcher(hhc);
        Pattern param = Pattern.compile("(?is)<param\\b[^>]*>");
        while (m.find()) {
            if (m.group(1) == null) {
                depth += m.group().charAt(1) == '/' ? -1 : 1;
                continue;
            }
            String name = null, local = null;
            Matcher pm = param.matcher(m.group(1));
            while (pm.find()) {
                String key = attr(pm.group(), "name"), val = attr(pm.group(), "value");
                if (key == null || val == null) continue;
                if (key.equalsIgnoreCase("Name") && name == null) name = unescape(val).trim();
                else if (key.equalsIgnoreCase("Local") && local == null) local = chmPath(val);
            }
            if (name != null) out.add(new Toc(name, local, Math.max(0, depth - 1)));
        }
        return out;
    }

    /** CHM 連結轉成書內相對路徑：去掉 ms-its:xxx.chm:: 前綴、反斜線、開頭斜線。 */
    static String chmPath(String local) {
        String s = unescape(local).trim().replace('\\', '/');
        int i = s.indexOf("::");
        if (i >= 0) s = s.substring(i + 2);
        if (s.isEmpty() || s.matches("(?i)[a-z]+:.*")) return null; // http: 等外部連結
        return resolve("", s);
    }

    // ---------------- EPUB ----------------

    private void loadEpub(InputStream in) throws Exception {
        String root = dir.getCanonicalPath() + File.separator;
        try (ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                File f = new File(dir, e.getName());
                if (!f.getCanonicalPath().startsWith(root)) continue;
                f.getParentFile().mkdirs();
                Files.copy(zin, f.toPath());
            }
        }

        String opfPath = null;
        File container = new File(dir, "META-INF/container.xml");
        if (container.isFile()) {
            Matcher m = Pattern.compile("(?is)<(?:\\w+:)?rootfile\\b[^>]*>").matcher(read(container));
            if (m.find()) opfPath = attr(m.group(), "full-path");
        }
        if (opfPath == null || file(opfPath) == null || !file(opfPath).isFile()) {
            File f = firstWithExt(dir, ".opf");
            if (f == null) throw new IOException("不是有效的 EPUB（找不到 content.opf）");
            opfPath = rel(f);
        }
        String opf = read(file(opfPath));

        Matcher tm = Pattern.compile("(?is)<dc:title\\b[^>]*>(.*?)</dc:title").matcher(opf);
        if (tm.find()) title = text(tm.group(1)).trim();

        Map<String, String> href = new HashMap<>();
        String navPath = null, ncxPath = null;
        Matcher im = Pattern.compile("(?is)<(?:\\w+:)?item\\b[^>]*>").matcher(opf);
        while (im.find()) {
            String tag = im.group(), id = attr(tag, "id"), h = attr(tag, "href");
            if (id == null || h == null) continue;
            String p = resolve(opfPath, h);
            href.put(id, p);
            String props = attr(tag, "properties"), type = attr(tag, "media-type");
            if (props != null && props.matches("(?s).*\\bnav\\b.*")) navPath = p;
            if ("application/x-dtbncx+xml".equals(type)) ncxPath = p;
        }
        Matcher sm = Pattern.compile("(?is)<(?:\\w+:)?spine\\b[^>]*>").matcher(opf);
        if (sm.find()) {
            String tocId = attr(sm.group(), "toc");
            if (tocId != null && href.containsKey(tocId)) ncxPath = href.get(tocId);
        }
        Matcher rm = Pattern.compile("(?is)<(?:\\w+:)?itemref\\b[^>]*>").matcher(opf);
        while (rm.find()) {
            String p = href.get(attr(rm.group(), "idref"));
            if (p != null && !"no".equalsIgnoreCase(attr(rm.group(), "linear"))) spine.add(stripAnchor(p));
        }

        if (navPath != null && file(navPath).isFile()) toc = parseNav(read(file(navPath)), navPath);
        if (toc.isEmpty() && ncxPath != null && file(ncxPath).isFile()) toc = parseNcx(read(file(ncxPath)), ncxPath);
        if (toc.isEmpty()) {
            List<Toc> list = new ArrayList<>();
            for (String p : spine) list.add(new Toc(p.substring(p.lastIndexOf('/') + 1), p, 0));
            toc = list;
        }
        if (!spine.isEmpty()) home = spine.get(0);
    }

    static List<Toc> parseNav(String html, String base) {
        Matcher n = Pattern.compile("(?is)<nav\\b[^>]*\\btype\\s*=\\s*[\"'][^\"']*\\btoc\\b[^>]*>(.*?)</nav\\s*>").matcher(html);
        String s = n.find() ? n.group(1) : html;
        List<Toc> out = new ArrayList<>();
        int depth = 0;
        Matcher m = Pattern.compile("(?is)<ol\\b|</ol\\s*>|<a\\b([^>]*)>(.*?)</a\\s*>").matcher(s);
        while (m.find()) {
            if (m.group(2) == null) {
                depth += m.group().charAt(1) == '/' ? -1 : 1;
                continue;
            }
            String name = text(m.group(2)).trim(), h = attr(m.group(1), "href");
            if (!name.isEmpty()) out.add(new Toc(name, h == null ? null : resolve(base, h), Math.max(0, depth - 1)));
        }
        return out;
    }

    static List<Toc> parseNcx(String ncx, String base) {
        List<Toc> out = new ArrayList<>();
        int depth = 0;
        String label = null;
        Matcher m = Pattern.compile("(?is)<navPoint\\b|</navPoint\\s*>|<text\\b[^>]*>(.*?)</text\\s*>|<content\\b([^>]*)>").matcher(ncx);
        while (m.find()) {
            String tok = m.group();
            if (m.group(1) != null) {
                if (label == null) label = text(m.group(1)).trim();
            } else if (m.group(2) != null) {
                String src = attr(m.group(2), "src");
                if (depth > 0 && label != null && src != null) out.add(new Toc(label, resolve(base, src), depth - 1));
                label = null;
            } else if (tok.charAt(1) == '/') {
                depth--;
            } else {
                depth++;
                label = null;
            }
        }
        return out;
    }

    // ---------------- TXT／Markdown ----------------

    private static final Pattern CHAPTER = Pattern.compile(
            "^\\s*(第\\s*[0-9０-９零〇一二兩两三四五六七八九十百千萬万]+\\s*[章回節节卷集部篇].{0,30}"
                    + "|序章.{0,20}|楔子.{0,20}|序[言幕]|前言|引子|後記|后记|尾[聲声].{0,20}|番外.{0,30}"
                    + "|(?i:chapter)\\s+\\d+.{0,40})\\s*$");

    private void loadText(InputStream in, boolean markdown) throws IOException {
        String s = decodeGuess(readAll(in));
        List<Toc> list = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        if (markdown) {
            List<Extension> ext = List.of(TablesExtension.create(), HeadingAnchorExtension.create());
            String html = HtmlRenderer.builder().extensions(ext).build()
                    .render(Parser.builder().extensions(ext).build().parse(s));
            body.append("<div class=md>").append(html).append("</div>");
            Matcher h = Pattern.compile("(?is)<h([1-6])\\b[^>]*\\bid=\"([^\"]+)\"[^>]*>(.*?)</h\\1>").matcher(html);
            int min = 6;
            while (h.find()) {
                int lv = h.group(1).charAt(0) - '0';
                min = Math.min(min, lv);
                list.add(new Toc(text(h.group(3)).trim(), "index.html#" + h.group(2), lv));
            }
            for (int i = 0; i < list.size(); i++) { // 最大的標題層級算第 0 層
                Toc e = list.get(i);
                list.set(i, new Toc(e.name, e.path, e.depth - min));
            }
        } else {
            body.append("<div class=txt>");
            int n = 0;
            for (String line : s.split("\r\n|\r|\n", -1)) {
                if (line.length() <= 40 && CHAPTER.matcher(line).matches()) {
                    String id = "c" + (++n);
                    list.add(new Toc(line.trim(), "index.html#" + id, 0));
                    body.append("<h3 id=").append(id).append('>').append(escape(line.trim())).append("</h3>");
                } else {
                    body.append(escape(line)).append('\n');
                }
            }
            body.append("</div>");
        }
        toc = list;
        String page = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>" + TEXT_CSS + "</style>"
                + "</head><body>" + body + "</body></html>";
        Files.write(new File(dir, "index.html").toPath(), page.getBytes(StandardCharsets.UTF_8));
        home = "index.html";
        spine.add(home);
    }

    private static final String TEXT_CSS =
            "body{margin:0 5%;font-size:18px;line-height:1.8;word-wrap:break-word}"
                    + ".txt{white-space:pre-wrap}h3{margin:1.2em 0 .4em}"
                    + "pre,code{background:rgba(127,127,127,.15);border-radius:4px}pre{padding:8px;overflow-x:auto}"
                    + "table{border-collapse:collapse}td,th{border:1px solid #999;padding:4px 8px}"
                    + "img{max-width:100%}"
                    + "@media (prefers-color-scheme:dark){body{background:#121212;color:#ddd}a{color:#8ab4f8}}";

    /** 繁簡最常用的字；Big5 與 GBK 的位元組常常兩種都解得開，用常用字出現次數決定哪個對。 */
    private static final String COMMON = "的一是不了在人有我他這这個个們们中來来上大為为和國国地到以說说時时要就出會会也你對对生能而子那得於于著着下自之年過过後后她";

    /** 純文字編碼判斷：BOM → UTF-8 → Big5（CP950）與 GB18030 擇優。 */
    static String decodeGuess(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xff) == 0xEF && (b[1] & 0xff) == 0xBB && (b[2] & 0xff) == 0xBF)
            return new String(b, 3, b.length - 3, StandardCharsets.UTF_8);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xFE) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFE && (b[1] & 0xff) == 0xFF) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        String utf8 = strict(b, StandardCharsets.UTF_8);
        if (utf8 != null) return utf8;
        String big5 = strict(b, pick("x-windows-950", "Big5"));
        String gb = new String(b, pick("GB18030", "GBK"));
        return big5 != null && common(big5) >= common(gb) ? big5 : gb;
    }

    private static String strict(byte[] b, Charset cs) {
        try {
            return cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static int common(String s) {
        int n = 0, end = Math.min(s.length(), 200_000); // ponytail: 只看前 20 萬字，夠判斷又不拖慢大檔
        for (int i = 0; i < end; i++) if (COMMON.indexOf(s.charAt(i)) >= 0) n++;
        return n;
    }

    // ---------------- 搜尋 ----------------

    /** 所有網頁的全文搜尋（不分大小寫），依閱讀順序，每頁一筆，最多 MAX_HITS 筆。 */
    List<Hit> search(String query) throws IOException {
        List<Hit> hits = new ArrayList<>();
        String q = query.trim();
        if (q.isEmpty()) return hits;
        Pattern p = Pattern.compile(Pattern.quote(q), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Pattern titleP = Pattern.compile("(?is)<title[^>]*>(.*?)</title");
        for (File f : pages()) {
            String html = decode(Files.readAllBytes(f.toPath()));
            String text = text(html);
            Matcher m = p.matcher(text);
            if (!m.find()) continue;
            int a = Math.max(0, m.start() - 25), z = Math.min(text.length(), m.end() + 40);
            Matcher tm = titleP.matcher(html);
            String tt = tm.find() ? text(tm.group(1)).trim() : "";
            hits.add(new Hit(rel(f), tt.isEmpty() ? f.getName() : tt,
                    (a > 0 ? "…" : "") + text.substring(a, z).trim() + (z < text.length() ? "…" : "")));
            if (hits.size() >= MAX_HITS) break;
        }
        return hits;
    }

    /** 所有網頁檔，閱讀順序裡的排前面，其餘依路徑。 */
    List<File> pages() {
        List<File> out = new ArrayList<>();
        collectPages(dir, out);
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < spine.size(); i++) idx.putIfAbsent(spine.get(i), i);
        out.sort(Comparator.<File>comparingInt(f -> idx.getOrDefault(rel(f), Integer.MAX_VALUE)).thenComparing(this::rel));
        return out;
    }

    /** 目前頁面在閱讀順序裡的前一頁／後一頁，沒有就回傳 null。 */
    String neighbor(String current, int step) {
        int i = spine.indexOf(stripAnchor(current));
        int j = i + step;
        return i < 0 || j < 0 || j >= spine.size() ? null : spine.get(j);
    }

    /** 給 WebView 預設編碼用的名稱（WHATWG 標籤）。 */
    String webEncoding() {
        String n = charset.name().toLowerCase(Locale.ROOT);
        if (n.contains("950") || n.contains("big5")) return "big5";
        if (n.contains("gb")) return "gb18030";
        if (n.contains("31j") || n.contains("shift")) return "shift_jis";
        if (n.contains("949") || n.contains("euc-kr")) return "euc-kr";
        if (n.contains("874") || n.contains("tis")) return "windows-874";
        return charset.name();
    }

    // ---------------- 工具 ----------------

    /** 網頁自己有宣告編碼就用它（gb2312／big5 這類舊標籤改用相容的超集），否則用整本書的編碼。 */
    String decode(byte[] b) {
        String head = new String(b, 0, Math.min(b.length, 2048), StandardCharsets.ISO_8859_1);
        Matcher m = Pattern.compile("(?i)(?:charset|encoding)\\s*=\\s*[\"']?([\\w.:-]+)").matcher(head);
        Charset cs = charset;
        if (m.find()) {
            String n = m.group(1).toLowerCase(Locale.ROOT);
            if (n.startsWith("gb")) cs = pick("GB18030", "GBK");
            else if (n.contains("big5")) cs = pick("x-windows-950", "Big5");
            else try { cs = Charset.forName(n); } catch (Exception ignored) { }
        }
        return new String(b, cs);
    }

    /** 依 CHM #SYSTEM 裡的語系代碼（LCID）決定舊式編碼。 */
    static Charset charsetFor(int lcid) {
        switch (lcid & 0xffff) {
            case 0x0404: case 0x0c04: case 0x1404: return pick("x-windows-950", "Big5");
            case 0x0804: case 0x1004: return pick("GB18030", "GBK");
            case 0x0411: return pick("windows-31j", "Shift_JIS");
            case 0x0412: return pick("x-windows-949", "EUC-KR");
            case 0x0419: case 0x0422: case 0x0423: case 0x0402: return pick("windows-1251");
            case 0x0405: case 0x0415: case 0x040e: return pick("windows-1250");
            case 0x0408: return pick("windows-1253");
            case 0x041f: return pick("windows-1254");
            case 0x040d: return pick("windows-1255");
            case 0x0401: return pick("windows-1256");
            case 0x041e: return pick("x-windows-874", "TIS-620");
            case 0x042a: return pick("windows-1258");
            case 65001: return StandardCharsets.UTF_8; // 有些工具把 UTF-8 碼頁寫在這裡
            default: return pick("windows-1252");
        }
    }

    private static Charset pick(String... names) {
        for (String n : names) if (Charset.isSupported(n)) return Charset.forName(n);
        return StandardCharsets.ISO_8859_1;
    }

    /** 把相對連結（可帶 #錨點、%編碼、../）依所在檔案解析成書內路徑。 */
    static String resolve(String baseFile, String href) {
        String h = unescape(href).trim(), frag = null;
        int i = h.indexOf('#');
        if (i >= 0) { frag = h.substring(i + 1); h = h.substring(0, i); }
        try { h = URLDecoder.decode(h.replace("+", "%2B"), "UTF-8"); } catch (Exception ignored) { }
        String path;
        if (h.isEmpty()) {
            path = baseFile;
        } else {
            String base = h.startsWith("/") ? "" : baseFile.substring(0, baseFile.lastIndexOf('/') + 1);
            Deque<String> parts = new ArrayDeque<>();
            for (String seg : (base + h).split("/")) {
                if (seg.equals("..")) parts.pollLast();
                else if (!seg.isEmpty() && !seg.equals(".")) parts.addLast(seg);
            }
            path = String.join("/", parts);
        }
        return frag == null || frag.isEmpty() ? path : path + "#" + frag;
    }

    static String stripAnchor(String p) {
        int i = p.indexOf('#');
        return i < 0 ? p : p.substring(0, i);
    }

    static String attr(String tag, String name) {
        Matcher m = Pattern.compile("(?i)(?<![\\w:-])" + Pattern.quote(name) + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(tag);
        if (!m.find()) return null;
        return m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
    }

    static String text(String html) {
        String s = html.replaceAll("(?is)<(script|style)\\b.*?</\\1\\s*>", " ")
                .replaceAll("(?s)<!--.*?-->", " ")
                .replaceAll("(?s)<[^>]*>", " ");
        return unescape(s).replaceAll("[\\s\\u00a0]+", " ");
    }

    static String unescape(String s) {
        if (s.indexOf('&') < 0) return s;
        Matcher m = Pattern.compile("&(#[xX][0-9a-fA-F]+|#\\d+|\\w+);").matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String e = m.group(1), r;
            try {
                if (e.startsWith("#x") || e.startsWith("#X")) r = new String(Character.toChars(Integer.parseInt(e.substring(2), 16)));
                else if (e.startsWith("#")) r = new String(Character.toChars(Integer.parseInt(e.substring(1))));
                else switch (e.toLowerCase(Locale.ROOT)) {
                    case "nbsp": r = " "; break;
                    case "amp": r = "&"; break;
                    case "lt": r = "<"; break;
                    case "gt": r = ">"; break;
                    case "quot": r = "\""; break;
                    case "apos": r = "'"; break;
                    default: r = m.group();
                }
            } catch (IllegalArgumentException ex) {
                r = m.group();
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(r));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 書內相對路徑對應的檔案；路徑為 null 時回傳 null。 */
    File file(String path) {
        return path == null ? null : new File(dir, stripAnchor(path));
    }

    String rel(File f) {
        return dir.toPath().relativize(f.toPath()).toString().replace('\\', '/');
    }

    private String read(File f) throws IOException {
        return decode(Files.readAllBytes(f.toPath()));
    }

    private static String cstr(byte[] d) {
        int n = 0;
        while (n < d.length && d[n] != 0) n++;
        return new String(d, 0, n, StandardCharsets.ISO_8859_1);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.transferTo(out);
        return out.toByteArray();
    }

    private static void collectPages(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) collectPages(f, out);
            else if (n.endsWith(".htm") || n.endsWith(".html") || n.endsWith(".xhtml")) out.add(f);
        }
    }

    private static File firstWithExt(File d, String ext) {
        List<File> fs = new ArrayList<>();
        collectAll(d, fs);
        fs.sort(Comparator.comparingInt((File f) -> f.getPath().length()).thenComparing(File::getPath));
        for (File f : fs) if (f.getName().toLowerCase(Locale.ROOT).endsWith(ext)) return f;
        return null;
    }

    private static void collectAll(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collectAll(f, out);
            else out.add(f);
        }
    }

    static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }
}
