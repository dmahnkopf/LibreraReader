package com.foobnix.drive.kosync;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.foobnix.android.utils.Dips;
import com.foobnix.pdf.info.R;

/** The KOReader sync in the settings: a switch, and the sign-in to the server. */
public final class KosyncDialog {

    private KosyncDialog() {
    }

    public static void bind(final Activity a, final CheckBox enabled, final TextView link) {
        final KosyncAccount account = KosyncAccount.get(a);
        enabled.setOnCheckedChangeListener(null);
        enabled.setChecked(account.isActive());
        link.setText(!account.isSignedIn() ? a.getString(R.string.sign_in)
                : account.rejected ? account.serverLabel() + ": " + a.getString(R.string.kosync_rejected)
                : account.serverLabel());
        final Runnable update = () -> bind(a, enabled, link);
        link.setOnClickListener(v -> signIn(a, update));
        enabled.setOnCheckedChangeListener((v, checked) -> {
            final KosyncAccount now = KosyncAccount.get(a);
            if (checked && !now.isSignedIn()) {
                update.run();
                signIn(a, update);
                return;
            }
            now.enabled = checked;
            Kosync.change(a, now);
            if (checked) {
                Kosync.sendSoon(a);
            }
        });
    }

    private static EditText field(LinearLayout parent, String hint, String text, int type) {
        final EditText e = new EditText(parent.getContext());
        e.setHint(hint);
        e.setSingleLine();
        e.setInputType(InputType.TYPE_CLASS_TEXT | type);
        e.setText(text);
        parent.addView(e);
        return e;
    }

    private static void signIn(final Activity a, final Runnable update) {
        final KosyncAccount account = KosyncAccount.get(a);
        final LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(Dips.DP_20, Dips.DP_10, Dips.DP_20, 0);
        final EditText server = field(l, a.getString(R.string.server) + " (https://…)", account.server,
                InputType.TYPE_TEXT_VARIATION_URI);
        // Hidden like a password: with Komga it is one
        final EditText user = field(l, a.getString(R.string.user_name), account.user,
                InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText password = field(l, a.getString(R.string.password), account.password,
                InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final TextView hint = new TextView(a);
        hint.setText(R.string.kosync_hint);
        hint.setPadding(0, Dips.DP_10, 0, 0);
        l.addView(hint);

        final AlertDialog dialog = new AlertDialog.Builder(a)
                .setTitle(Kosync.NAME)
                .setView(l)
                .setPositiveButton(R.string.sign_in, null)
                .setNegativeButton(R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> {
            final Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            ok.setOnClickListener(v -> {
                if (server.getText().toString().trim().isEmpty()) {
                    server.requestFocus();
                    return;
                }
                account.server = KosyncClient.normalize(server.getText().toString());
                account.user = user.getText().toString().trim();
                account.password = password.getText().toString();
                test(a, account, () -> {
                    dialog.dismiss();
                    update.run();
                });
            });
        });
        dialog.show();
    }

    /** Asks the server first: only an account it accepts is kept. */
    private static void test(final Activity a, final KosyncAccount account, final Runnable done) {
        final ProgressDialog progress = new ProgressDialog(a);
        progress.setMessage(a.getString(R.string.please_wait));
        progress.setCancelable(false);
        progress.show();
        new Thread(() -> {
            String error = null;
            try {
                account.client().authorize();
            } catch (KosyncClient.HttpException e) {
                error = e.isRejected() ? a.getString(R.string.kosync_rejected) : e.getMessage();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String message = error;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) {
                    return;
                }
                progress.dismiss();
                if (message != null) {
                    Toast.makeText(a, a.getString(R.string.fail) + ": " + message, Toast.LENGTH_LONG).show();
                    return;
                }
                account.enabled = true;
                account.rejected = false;
                Kosync.change(a, account);
                Kosync.sendSoon(a);
                Toast.makeText(a, R.string.success, Toast.LENGTH_SHORT).show();
                done.run();
            });
        }, "@T Kosync sign-in").start();
    }
}
