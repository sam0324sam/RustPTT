/*
 * Copyright (C) 2016 Andrew Comminos <andrew@comminos.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.preference;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

import se.lublin.humla.net.Pkcs12CertStore;
import se.lublin.mumla.R;
import se.lublin.mumla.app.BaseClarityActivity;
import se.lublin.mumla.app.UiBackgroundExecutor;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Created by andrew on 11/01/16.
 */
public class CertificateImportActivity extends BaseClarityActivity {
    private static final String TAG = CertificateImportActivity.class.getName();
    public static final int REQUEST_FILE = 0;
    private static final int MAX_CERT_BYTES = 1024 * 1024; // 1 MB safety cap

    private AlertDialog mPasswordDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (savedInstanceState == null) {
            Intent fileIntent = new Intent(Intent.ACTION_GET_CONTENT);
            fileIntent.setType("*/*");
            fileIntent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(fileIntent, REQUEST_FILE);
        }
    }

    @Override
    protected void onDestroy() {
        if (mPasswordDialog != null && mPasswordDialog.isShowing()) {
            mPasswordDialog.setOnCancelListener(null);
            mPasswordDialog.dismiss();
        }
        mPasswordDialog = null;
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode != REQUEST_FILE) {
            return;
        }

        if (resultCode == RESULT_CANCELED || data == null || data.getData() == null) {
            finish();
            return;
        }

        final Uri uri = data.getData();
        final Context appContext = getApplicationContext();
        UiBackgroundExecutor.execute(() -> {
            byte[] rawBytes;
            try (InputStream is = appContext.getContentResolver().openInputStream(uri)) {
                if (is == null) {
                    throw new IOException("Null InputStream for uri: " + uri);
                }
                rawBytes = readAllBytesBounded(is, MAX_CERT_BYTES);
            } catch (Exception e) {
                Log.w(TAG, "Failed to read certificate input stream", e);
                TelemetryStore.getInstance(appContext).recordEvent("UI-504", 1, 1);
                UiBackgroundExecutor.postMain(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, R.string.invalid_certificate, Toast.LENGTH_LONG).show();
                        finish();
                    }
                });
                return;
            }

            String displayName = queryDisplayName(appContext, uri);
            if (displayName == null || displayName.isEmpty()) {
                displayName = UUID.randomUUID().toString() + ".p12";
            }

            final String finalName = displayName;
            UiBackgroundExecutor.postMain(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    storeKeystore(new char[0], finalName, rawBytes);
                }
            });
        });
    }

    private static byte[] readAllBytesBounded(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int total = 0;
        int read;
        while ((read = is.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Certificate file exceeds max size: " + maxBytes);
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static String queryDisplayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query display name", e);
        }
        return null;
    }

    private void storeKeystore(final char[] password, final String fileName, final byte[] rawBytes) {
        final Context appContext = getApplicationContext();
        UiBackgroundExecutor.execute(() -> {
            Pkcs12CertStore.DecodedIdentity identity;
            try {
                identity = Pkcs12CertStore.decode(rawBytes, new String(password));
            } catch (Pkcs12CertStore.WrongPasswordException e) {
                UiBackgroundExecutor.postMain(() -> promptPasswordAndRetry(fileName, rawBytes));
                return;
            } catch (IOException e) {
                Log.w(TAG, "Failed to parse PKCS12 certificate", e);
                TelemetryStore.getInstance(appContext).recordEvent("UI-504", 1, 2);
                UiBackgroundExecutor.postMain(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, R.string.invalid_certificate, Toast.LENGTH_LONG).show();
                        finish();
                    }
                });
                return;
            }

            byte[] normalizedP12;
            try {
                normalizedP12 = Pkcs12CertStore.encode(
                        identity.privateKey, identity.certificateChain, "Humla Key", "");
            } catch (IOException e) {
                Log.w(TAG, "Failed to serialize certificate without password", e);
                TelemetryStore.getInstance(appContext).recordEvent("UI-504", 1, 4);
                UiBackgroundExecutor.postMain(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, R.string.certificate_load_failed, Toast.LENGTH_LONG).show();
                        finish();
                    }
                });
                return;
            }

            MumlaDatabase database = new MumlaSQLiteDatabase(appContext);
            try {
                database.addCertificate(fileName, normalizedP12);
            } finally {
                database.close();
            }

            UiBackgroundExecutor.postMain(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    Toast.makeText(this, getString(R.string.certificate_import_success, fileName),
                            Toast.LENGTH_LONG).show();
                    finish();
                }
            });
        });
    }

    private void promptPasswordAndRetry(final String fileName, final byte[] rawBytes) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final EditText passwordField = new EditText(this);
        passwordField.setHint(R.string.password);
        passwordField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        mPasswordDialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.decrypt_certificate)
                .setView(passwordField)
                .setOnCancelListener(dialog -> finish())
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> finish())
                .setPositiveButton(android.R.string.ok, (dialog, which) ->
                        storeKeystore(passwordField.getText().toString().toCharArray(), fileName, rawBytes))
                .show();
    }
}
