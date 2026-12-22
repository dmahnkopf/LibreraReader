package com.foobnix.drive.kosync;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.foobnix.android.utils.LOG;
import com.foobnix.drive.OpenBookSync;
import com.foobnix.model.AppBook;
import com.foobnix.model.AppSP;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.pdf.search.activity.HorizontalModeController;

import org.ebookdroid.common.settings.SettingsManager;

/** The open book's side of the KOReader sync: asks when it comes to the front, writes down when it goes. */
public class KosyncReader {

    private static final long POLL_MS = 500;
    /** A long book is laid out for a while before its pages are known. */
    private static final int POLLS = 240;

    private final Activity activity;
    private final OpenBookSync.ControllerSource controller;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Grows with every coming and going: an answer to an earlier one is no longer wanted. */
    private int visit;
    private boolean opened;
    private AlertDialog dialog;

    public KosyncReader(Activity activity, OpenBookSync.ControllerSource controller) {
        this.activity = activity;
        this.controller = controller;
    }

    public void onResume() {
        visit++;
        opened = false;
        if (KosyncAccount.get(activity).isActive()) {
            await(visit, 0, 0);
        }
    }

    /** Waits until the book is laid out and stands at its place, the same page twice in a row. */
    private void await(final int at, final int polls, final int lastPage) {
        main.postDelayed(() -> {
            if (at != visit || polls > POLLS || activity.isFinishing()) {
                return;
            }
            final KosyncSync.Place place = place();
            if (place == null || place.page != lastPage) {
                await(at, polls + 1, place == null ? 0 : place.page);
                return;
            }
            opened = true;
            ask(at, place);
        }, POLL_MS);
    }

    private void ask(final int at, final KosyncSync.Place place) {
        final Context c = activity.getApplicationContext();
        Kosync.executor.execute(() -> {
            try {
                final KosyncSync sync = Kosync.sync(c);
                final KosyncSync.Offer offer = sync.open(place);
                final boolean rejected = KosyncAccount.get(c).rejected;
                main.post(() -> {
                    if (at != visit || activity.isFinishing()) {
                        return;
                    }
                    if (rejected) {
                        Toast.makeText(activity, Kosync.NAME + ": " + activity.getString(R.string.kosync_rejected), Toast.LENGTH_LONG).show();
                    } else if (offer != null) {
                        show(sync, offer);
                    }
                });
            } catch (Exception e) {
                LOG.e(e);
            }
        });
    }

    private void show(final KosyncSync sync, final KosyncSync.Offer offer) {
        final String where = offer.page == 0 ? offer.percent() : offer.page + "/" + offer.pages + " (" + offer.percent() + ")";
        dialog = new AlertDialog.Builder(activity)
                .setTitle(Kosync.NAME)
                .setMessage(activity.getString(R.string.kosync_continue, offer.device(), where))
                .setPositiveButton(R.string.yes, (d, w) -> {
                    go(offer);
                    Kosync.executor.execute(() -> sync.accept(offer));
                })
                .setNegativeButton(R.string.no, (d, w) -> {
                    final Context c = activity.getApplicationContext();
                    Kosync.executor.execute(() -> {
                        sync.decline(offer);
                        // A position that waited for this answer
                        Kosync.sendSoon(c);
                    });
                })
                // Not away by a touch beside it: that would leave the question open
                .setCancelable(false)
                .create();
        dialog.show();
    }

    private void go(final KosyncSync.Offer offer) {
        final DocumentController dc = controller.get();
        if (dc == null || dc.getPageCount() <= 0) {
            return;
        }
        if (offer.page > 0) {
            dc.onGoToPage(within(dc, toShown(dc, offer.page)));
            return;
        }
        final int at = visit;
        // Off the main thread, where foliate answers nothing and MuPDF looks only nearby
        Kosync.executor.execute(() -> {
            final int page = dc.getBookmarkPage(offer.position.percentage, null, offer.text);
            main.post(() -> {
                if (at == visit && !activity.isFinishing()) {
                    dc.onGoToPage(within(dc, page));
                }
            });
        });
    }

    private static int within(DocumentController dc, int page) {
        return Math.max(1, Math.min(dc.getPageCount(), page));
    }

    public void onPause() {
        visit++;
        if (dialog != null) {
            // Unanswered: asked again next time
            dialog.dismiss();
            dialog = null;
        }
        if (!opened) {
            return;
        }
        opened = false;
        final KosyncSync.Place place = place();
        if (place == null) {
            return;
        }
        final Context c = activity.getApplicationContext();
        Kosync.executor.execute(() -> {
            try {
                if (Kosync.sync(c).leave(place)) {
                    Kosync.sendSoon(c);
                }
            } catch (Exception e) {
                LOG.e(e);
            }
        });
    }

    private KosyncSync.Place place() {
        try {
            final DocumentController dc = controller.get();
            if (dc == null || dc.getCurrentBook() == null || dc.getPageCount() <= 0) {
                return null;
            }
            final int shown = dc.getCurentPageFirst1();
            final int count = dc.getPageCount();
            final int page = toFile(dc, shown);
            final int pages = Math.max(page, toFile(dc, count));
            final AppBook book = SettingsManager.getBookSettings();
            // The words and the exact place are of the page only while the record is
            final boolean same = book != null && dc.getCurrentBook().getPath().equals(book.path)
                    && book.getCurrentPage(count).viewIndex + 1 == shown;
            return new KosyncSync.Place(dc.getCurrentBook(), page, pages, (float) shown / count,
                    same ? book.cfi : null, same ? book.pt : null);
        } catch (Exception e) {
            LOG.e(e);
            return null;
        }
    }

    // The page shown is half a page of the file with split pages, and two of them side by side
    // (only in the book mode), the first alone when it is a cover.

    private static boolean isDouble(DocumentController dc) {
        return AppSP.get().isDouble && dc instanceof HorizontalModeController;
    }

    private static int toFile(DocumentController dc, int shown) {
        if (AppSP.get().isCut) {
            return (shown + 1) / 2;
        }
        if (isDouble(dc)) {
            return Math.max(1, AppSP.get().isDoubleCoverAlone ? shown * 2 - 2 : shown * 2 - 1);
        }
        return shown;
    }

    private static int toShown(DocumentController dc, int page) {
        if (AppSP.get().isCut) {
            return page * 2 - 1;
        }
        if (isDouble(dc)) {
            return AppSP.get().isDoubleCoverAlone ? page / 2 + 1 : (page + 1) / 2;
        }
        return page;
    }
}
