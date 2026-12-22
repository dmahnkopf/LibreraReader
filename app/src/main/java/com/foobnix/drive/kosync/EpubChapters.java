package com.foobnix.drive.kosync;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Which file of an EPUB a place is in, counted along the reading order as sync servers do.
 *
 * Read from the book itself rather than asked of the engine: MuPDF does not tell, and the number has
 * to be the same whichever engine draws the book.
 */
class EpubChapters {

    /** The spine's entry in a CFI: epubcfi(/6/14!/4/2) is the seventh. */
    private static final Pattern CFI = Pattern.compile("^epubcfi\\(/\\d+/(\\d+)");
    /** Files either side of the estimate the page's text is looked for in. */
    private static final int RANGE = 6;
    /** As much as {@code AppBook.pt} holds: short enough not to run over the page's end. */
    private static final int BEGINNING = 48;
    private static final int NEEDLE = 24;
    private static final int NEEDLE_MIN = 8;

    private EpubChapters() {
    }

    /**
     * The chapter, from 1.
     *
     * @param cfi      the exact place, null when the engine names none
     * @param pageText the first words of the page, null when not known
     */
    static int find(File book, float percent, String cfi, String pageText) throws IOException {
        try (ZipFile zip = new ZipFile(book)) {
            final List<String> spine = spine(zip);
            final List<String> chapters = chapters(spine);
            if (chapters.isEmpty()) {
                throw new IOException("EPUB without a reading order");
            }
            final Matcher m = cfi == null ? null : CFI.matcher(cfi);
            if (m != null && m.find()) {
                final int entry = Integer.parseInt(m.group(1)) / 2 - 1;
                if (entry >= 0 && entry < spine.size() && spine.get(entry) != null) {
                    return chapters.indexOf(spine.get(entry)) + 1;
                }
            }
            final int estimate = estimate(zip, chapters, percent);
            // All of the text first: chapters can begin alike. Then less, as another engine can put
            // something between its words
            for (int length : new int[]{Integer.MAX_VALUE, NEEDLE}) {
                final String needle = letters(pageText, length);
                if (needle.length() < NEEDLE_MIN) {
                    break;
                }
                for (int i = 0; i <= RANGE; i++) {
                    if (has(zip, chapters, estimate + i, needle)) {
                        return estimate + i + 1;
                    }
                    if (i > 0 && has(zip, chapters, estimate - i, needle)) {
                        return estimate - i + 1;
                    }
                }
            }
            return estimate + 1;
        }
    }

    /** The first words of a chapter, to find its page by; null when it has none. */
    static String beginning(File book, int chapter) throws IOException {
        try (ZipFile zip = new ZipFile(book)) {
            final List<String> chapters = chapters(spine(zip));
            final ZipEntry entry = chapter < 1 || chapter > chapters.size() ? null : zip.getEntry(chapters.get(chapter - 1));
            if (entry == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(entry)) {
                final String text = Jsoup.parse(in, null, "").body().text().trim();
                if (text.length() <= BEGINNING) {
                    return text.isEmpty() ? null : text;
                }
                final int space = text.lastIndexOf(' ', BEGINNING);
                return text.substring(0, space > BEGINNING / 2 ? space : BEGINNING);
            }
        }
    }

    /** A file listed twice is one chapter. */
    private static List<String> chapters(List<String> spine) {
        final List<String> chapters = new ArrayList<>();
        for (String name : spine) {
            if (name != null && !chapters.contains(name)) {
                chapters.add(name);
            }
        }
        return chapters;
    }

    /** The files in reading order; null for an entry that names none. */
    private static List<String> spine(ZipFile zip) throws IOException {
        String opfName = null;
        for (Element e : xml(zip, "META-INF/container.xml").getAllElements()) {
            if (is(e, "rootfile")) {
                opfName = e.attr("full-path");
                break;
            }
        }
        if (opfName == null) {
            throw new IOException("EPUB without a package file");
        }
        final String folder = opfName.contains("/") ? opfName.substring(0, opfName.lastIndexOf('/') + 1) : "";
        final Map<String, String> manifest = new HashMap<>();
        final List<String> refs = new ArrayList<>();
        for (Element e : xml(zip, opfName).getAllElements()) {
            if (is(e, "item")) {
                manifest.put(e.attr("id"), resolve(folder, e.attr("href")));
            } else if (is(e, "itemref")) {
                refs.add(e.attr("idref"));
            }
        }
        final List<String> spine = new ArrayList<>();
        for (String ref : refs) {
            spine.add(manifest.get(ref));
        }
        return spine;
    }

    private static boolean is(Element e, String name) {
        final String tag = e.tagName();
        return tag.substring(tag.indexOf(':') + 1).equalsIgnoreCase(name);
    }

    private static Document xml(ZipFile zip, String name) throws IOException {
        final ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("EPUB without " + name);
        }
        try (InputStream in = zip.getInputStream(entry)) {
            return Jsoup.parse(in, null, "", Parser.xmlParser());
        }
    }

    private static String resolve(String folder, String href) {
        String name = href;
        try {
            // "+" is a plus in a path, not a space
            name = URLDecoder.decode(href.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {
        }
        final List<String> parts = new ArrayList<>();
        for (String part : (name.startsWith("/") ? name : folder + name).split("/")) {
            if (part.equals("..") && !parts.isEmpty()) {
                parts.remove(parts.size() - 1);
            } else if (!part.isEmpty() && !part.equals(".") && !part.equals("..")) {
                parts.add(part);
            }
        }
        return String.join("/", parts);
    }

    /** From the sizes of the files: near, but near a chapter's end it can be the next one. */
    private static int estimate(ZipFile zip, List<String> chapters, float percent) {
        final long[] sizes = new long[chapters.size()];
        long total = 0;
        for (int i = 0; i < sizes.length; i++) {
            final ZipEntry entry = zip.getEntry(chapters.get(i));
            sizes[i] = Math.max(1, entry == null ? 1 : entry.getSize());
            total += sizes[i];
        }
        long sum = 0;
        for (int i = 0; i < sizes.length; i++) {
            sum += sizes[i];
            if (sum >= (double) percent * total) {
                return i;
            }
        }
        return sizes.length - 1;
    }

    private static boolean has(ZipFile zip, List<String> chapters, int index, String needle) throws IOException {
        if (index < 0 || index >= chapters.size()) {
            return false;
        }
        final ZipEntry entry = zip.getEntry(chapters.get(index));
        if (entry == null) {
            return false;
        }
        try (InputStream in = zip.getInputStream(entry)) {
            return letters(Jsoup.parse(in, null, "").body().text(), Integer.MAX_VALUE).contains(needle);
        }
    }

    /** Without spaces and hyphens: engines and layouts cut words in different places. */
    private static String letters(String text, int max) {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; text != null && i < text.length() && b.length() < max; i++) {
            final char c = text.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && "-\u00AD\u2010\u2011".indexOf(c) < 0) {
                b.append(Character.toLowerCase(c));
            }
        }
        return b.toString();
    }
}
