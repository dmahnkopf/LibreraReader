package com.foobnix.drive.kosync;

import com.foobnix.drive.kosync.KosyncClient.HttpException;
import com.foobnix.drive.kosync.KosyncClient.Position;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * When a position of another device is offered, and when the own one is sent.
 *
 * The server keeps one position per book and no time, so the last one sent is the newest. One that
 * another device sent is therefore never overwritten before the reader has seen it: it is offered
 * when the book is opened, and only after the answer is the own position sent again. The own position
 * is written down first and sent when there is a connection.
 *
 * No Android in here, so that it runs in plain tests. Every method may wait for the network.
 */
public class KosyncSync {

    /** Where a book is open. Pages are those of the file, from 1. */
    public static class Place {
        public final File book;
        public final int page;
        public final int pages;
        public final float percent;
        /** The exact place and the first words of the page, as {@code AppBook} keeps them; or null. */
        public final String cfi;
        public final String pageText;

        public Place(File book, int page, int pages, float percent, String cfi, String pageText) {
            this.book = book;
            this.page = page;
            this.pages = pages;
            this.percent = percent;
            this.cfi = cfi;
            this.pageText = pageText;
        }
    }

    /** Another device's position, waiting for {@link #accept} or {@link #decline}. */
    public static class Offer {
        public final Position position;
        /** The page to go to, from 1; 0 for an EPUB, whose pages every device counts for itself. */
        public final int page;
        public final int pages;
        /** The first words at the offered place, when they are known: the percentage is only near. */
        public final String text;

        Offer(Position position, int page, int pages, String text) {
            this.text = text;
            this.position = position;
            this.page = page;
            this.pages = pages;
        }

        public String device() {
            return position.device.isEmpty() ? "KOReader" : position.device;
        }

        public String percent() {
            return Math.round(position.percentage * 100) + "%";
        }
    }

    public enum Sent {
        DONE,
        /** No connection, or the server is not well. */
        LATER
    }

    /** EPUB positions nearer than this are the same: no two layouts agree better. */
    private static final float SAME_PERCENT = 0.005f;

    private final File stateFile;
    private final KosyncAccount account;
    private final KosyncClient client;
    private final Runnable onRejected;
    private final Map<String, Place> opened = new HashMap<>();
    private JSONObject state;

    /**
     * @param stateFile  what is still to be sent and what was answered, by book
     * @param onRejected the server refused the account, which is marked so and has to be saved
     */
    public KosyncSync(File stateFile, KosyncAccount account, KosyncClient client, Runnable onRejected) {
        this.stateFile = stateFile;
        this.account = account;
        this.client = client;
        this.onRejected = onRejected;
    }

    static boolean isEpub(File book) {
        return book.getName().toLowerCase(Locale.US).endsWith(".epub");
    }

    /** The formats both KOReader and a sync server can place a page in. */
    public static boolean isSupported(File book) {
        final String name = book.getName().toLowerCase(Locale.US);
        return isEpub(book) || name.endsWith(".pdf") || name.endsWith(".cbz") || name.endsWith(".cbr");
    }

    private boolean canSync(File book) {
        return account.isActive() && !account.rejected && isSupported(book) && book.isFile();
    }

    /** A book was opened or came back to the front. Null when there is nothing to offer. */
    public synchronized Offer open(Place place) {
        opened.put(place.book.getPath(), place);
        if (!canSync(place.book)) {
            return null;
        }
        try {
            final String document = KosyncClient.partialMd5(place.book);
            final Position remote = client.get(document);
            if (!isNews(remote, place)) {
                return null;
            }
            if (!isEpub(place.book)) {
                return new Offer(remote, pageOf(remote, place), place.pages, null);
            }
            final int chapter = remote.chapterStart();
            return new Offer(remote, 0, place.pages, chapter == 0 ? null : beginning(place.book, chapter));
        } catch (IOException e) {
            failed(e);
            return null;
        }
    }

    /** The reader goes to the offered place. What was read here before no longer counts. */
    public synchronized void accept(Offer offer) {
        final JSONObject book = book(offer.position.document);
        put(book, "answered", offer.position.signature());
        book.remove("pending");
        save();
    }

    /** The reader stays: the own position is the newer one from now on. */
    public synchronized void decline(Offer offer) {
        put(book(offer.position.document), "answered", offer.position.signature());
        save();
    }

    /**
     * The reader left the book. Only writes the position down; {@link #send} sends it.
     *
     * @return whether there is something to send
     */
    public synchronized boolean leave(Place place) {
        final Place from = opened.put(place.book.getPath(), place);
        if (!canSync(place.book) || from == null || isSame(from, place)) {
            // Only looked at: that must not move the other devices
            return false;
        }
        try {
            final JSONObject pending = new JSONObject();
            pending.put("path", place.book.getPath());
            pending.put("page", place.page);
            pending.put("pages", place.pages);
            pending.put("percent", place.percent);
            pending.put("cfi", place.cfi);
            pending.put("text", place.pageText);
            put(book(KosyncClient.partialMd5(place.book)), "pending", pending);
            save();
            return true;
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    /** Sends every position written down, except where another device's is still to be answered. */
    public synchronized Sent send() {
        if (!account.isActive() || account.rejected) {
            return Sent.DONE;
        }
        final List<String> documents = new ArrayList<>();
        final Iterator<String> keys = state().keys();
        while (keys.hasNext()) {
            documents.add(keys.next());
        }
        Sent result = Sent.DONE;
        for (String document : documents) {
            final JSONObject book = book(document);
            final JSONObject pending = book.optJSONObject("pending");
            if (pending == null) {
                continue;
            }
            final Place place = new Place(new File(pending.optString("path")), pending.optInt("page"),
                    pending.optInt("pages"), (float) pending.optDouble("percent"),
                    pending.has("cfi") ? pending.optString("cfi") : null,
                    pending.has("text") ? pending.optString("text") : null);
            try {
                final Position remote = client.get(document);
                if (isNews(remote, place)) {
                    continue;
                }
                if (remote == null || !isSame(remote, place)) {
                    client.put(position(document, place));
                }
                book.remove("pending");
            } catch (IOException e) {
                if (failed(e)) {
                    result = Sent.LATER;
                } else if (account.rejected) {
                    break;
                } else {
                    // Unknown to the server, there twice, or not to its liking: no use trying again
                    book.remove("pending");
                }
            }
        }
        save();
        return result;
    }

    private Position position(String document, Place place) throws IOException {
        final Position p = new Position();
        p.document = document;
        p.percentage = Math.max(0f, Math.min(1f, place.percent));
        p.device = account.device;
        p.deviceId = account.deviceId;
        if (isEpub(place.book)) {
            try {
                // KOReader's name for the start of a chapter
                p.progress = "/body/DocFragment[" + EpubChapters.find(place.book, p.percentage, place.cfi, place.pageText) + "].0";
            } catch (IOException | RuntimeException e) {
                // A book that is gone or damaged is not a connection that will come back
                throw new HttpException(400, "Unreadable EPUB");
            }
        } else {
            p.progress = String.valueOf(place.page);
        }
        return p;
    }

    /** Sent by another device, somewhere else, and not answered yet. */
    private boolean isNews(Position remote, Place place) {
        return remote != null
                && !account.deviceId.equals(remote.deviceId)
                && !remote.signature().equals(book(remote.document).optString("answered"))
                && !isSame(remote, place);
    }

    private static String beginning(File book, int chapter) {
        try {
            return EpubChapters.beginning(book, chapter);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean isSame(Position remote, Place place) {
        if (isEpub(place.book)) {
            if (remote.chapterStart() > 0) {
                try {
                    // Going there would only lose the place in the chapter
                    return remote.chapterStart() == EpubChapters.find(place.book, place.percent, place.cfi, place.pageText);
                } catch (IOException | RuntimeException e) {
                    return false;
                }
            }
            return Math.abs(remote.percentage - place.percent) < SAME_PERCENT;
        }
        return pageOf(remote, place) == place.page;
    }

    private static boolean isSame(Place a, Place b) {
        return isEpub(a.book) ? a.percent == b.percent : a.page == b.page;
    }

    private static int pageOf(Position remote, Place place) {
        int page;
        try {
            page = Integer.parseInt(remote.progress.trim());
        } catch (NumberFormatException e) {
            page = Math.round(remote.percentage * place.pages);
        }
        return Math.max(1, Math.min(place.pages, page));
    }

    /** @return whether it is worth trying again later */
    private boolean failed(IOException e) {
        if (!(e instanceof HttpException)) {
            return true;
        }
        final HttpException http = (HttpException) e;
        if (http.isRejected()) {
            // Servers lock an address out after a few of these
            account.rejected = true;
            onRejected.run();
        }
        return http.isTemporary();
    }

    // ---- what is written down ----

    private JSONObject state() {
        if (state == null) {
            try {
                state = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
            } catch (IOException | JSONException e) {
                state = new JSONObject();
            }
        }
        return state;
    }

    private JSONObject book(String document) {
        JSONObject book = state().optJSONObject(document);
        if (book == null) {
            book = new JSONObject();
            put(state(), document, book);
        }
        return book;
    }

    private static void put(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void save() {
        final Iterator<String> keys = state().keys();
        while (keys.hasNext()) {
            final JSONObject book = state().optJSONObject(keys.next());
            if (book == null || book.length() == 0) {
                keys.remove();
            }
        }
        try {
            final File part = new File(stateFile.getPath() + ".part");
            Files.write(part.toPath(), state().toString().getBytes(StandardCharsets.UTF_8));
            Files.move(part.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // Kept in memory; the next save tries again
        }
    }
}
