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

import static android.os.Build.VERSION.SDK_INT;

import android.Manifest;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

import se.lublin.mumla.R;
import se.lublin.mumla.app.BaseClarityActivity;
import se.lublin.mumla.db.DatabaseCertificate;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Created by andrew on 12/01/16.
 */
public class CertificateExportActivity extends BaseClarityActivity implements DialogInterface.OnClickListener {
    private static final String TAG = CertificateExportActivity.class.getName();

    /**
     * The name of the directory to export to on external storage.
     */
    private static final String EXTERNAL_STORAGE_DIR = "Mumla";
    private static final String STATE_PENDING_CERT_ID = "pending_cert_id";

    private MumlaDatabase mDatabase;
    private List<DatabaseCertificate> mCertificates;
    private AlertDialog mActiveDialog;

    private final ActivityResultLauncher<String> documentCreator =
            registerForActivityResult(new CreateDocument("application/x-pkcs12"), this::onDocumentCreated);
    private static final int PERMISSIONS_REQUEST_WRITE_EXTERNAL_STORAGE = 2;
    private DatabaseCertificate mCertificatePending = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDatabase = MumlaSQLiteDatabase.getInstance(this);
        mCertificates = mDatabase.getCertificates();

        if (savedInstanceState != null && savedInstanceState.containsKey(STATE_PENDING_CERT_ID)) {
            long pendingId = savedInstanceState.getLong(STATE_PENDING_CERT_ID, -1L);
            if (pendingId >= 0 && mCertificates != null) {
                for (DatabaseCertificate cert : mCertificates) {
                    if (cert.getId() == pendingId) {
                        mCertificatePending = cert;
                        return;
                    }
                }
            }
        }

        CharSequence[] labels = new CharSequence[mCertificates.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = mCertificates.get(i).getName();
        }

        mActiveDialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.pref_export_certificate_title)
                .setItems(labels, this)
                .setOnCancelListener(dialog -> finish())
                .show();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mCertificatePending != null) {
            outState.putLong(STATE_PENDING_CERT_ID, mCertificatePending.getId());
        }
    }

    @Override
    protected void onDestroy() {
        if (mActiveDialog != null && mActiveDialog.isShowing()) {
            mActiveDialog.setOnDismissListener(null);
            mActiveDialog.setOnCancelListener(null);
            mActiveDialog.dismiss();
        }
        mActiveDialog = null;
        super.onDestroy();
    }

    @Override
    public void onClick(DialogInterface dialog, int which) {
        if (mCertificates == null || which < 0 || which >= mCertificates.size()) {
            finish();
            return;
        }
        DatabaseCertificate certificate = mCertificates.get(which);
        if (SDK_INT >= Build.VERSION_CODES.R) {
            mCertificatePending = certificate;
            documentCreator.launch(certificate.getName());
        } else {
            saveCertificateClassic(certificate);
        }
    }

    private void onDocumentCreated(Uri uri) {
        if (uri != null && mCertificatePending != null) {
            try {
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) {
                    TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 1);
                    showErrorDialog(R.string.externalStorageUnavailable);
                    return;
                }
                String displayName = queryDisplayName(uri);
                if (writeCertificate(os, mCertificatePending, displayName != null ? displayName : "<unknown>")) {
                    finish();
                }
            } catch (FileNotFoundException e) {
                Log.w(TAG, "FileNotFound on output file picked by user", e);
                TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 2);
                showErrorDialog(R.string.externalStorageUnavailable);
            }
            mCertificatePending = null;
        } else {
            if (mCertificatePending == null) {
                Log.w(TAG, "No pending certificate after user picked output file");
            }
            mCertificatePending = null;
            finish();
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query output display name", e);
        }
        return null;
    }

    private void saveCertificateClassic(DatabaseCertificate certificate) {
        if (ContextCompat.checkSelfPermission(CertificateExportActivity.this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(CertificateExportActivity.this,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    PERMISSIONS_REQUEST_WRITE_EXTERNAL_STORAGE);
            mCertificatePending = certificate;
            return;
        }

        if (!Environment.getExternalStorageState().equals(Environment.MEDIA_MOUNTED)) {
            TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 3);
            showErrorDialog(R.string.externalStorageUnavailable);
            return;
        }
        File storageDirectory = Environment.getExternalStorageDirectory();
        File mumlaDirectory = new File(storageDirectory, EXTERNAL_STORAGE_DIR);
        if (!mumlaDirectory.exists() && !mumlaDirectory.mkdir()) {
            TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 4);
            showErrorDialog(R.string.externalStorageUnavailable);
            return;
        }
        File outputFile = new File(mumlaDirectory, certificate.getName());
        FileOutputStream fos;
        try {
            fos = new FileOutputStream(outputFile);
        } catch (FileNotFoundException e) {
            TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 5);
            showErrorDialog(R.string.externalStorageUnavailable);
            return;
        }
        if (writeCertificate(fos, certificate, outputFile.getAbsolutePath())) {
            finish();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSIONS_REQUEST_WRITE_EXTERNAL_STORAGE) {
            DatabaseCertificate pending = mCertificatePending;
            mCertificatePending = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pending != null) {
                    saveCertificateClassic(pending);
                } else {
                    Log.w(TAG, "No pending certificate after permission was granted");
                    finish();
                }
            } else {
                Toast.makeText(CertificateExportActivity.this, getString(R.string.grant_perm_storage),
                        Toast.LENGTH_LONG).show();
                finish();
            }
        }
    }

    private boolean writeCertificate(OutputStream fos, DatabaseCertificate cert, String path) {
        byte[] data = mDatabase.getCertificateData(cert.getId());
        if (data == null) {
            try {
                fos.close();
            } catch (IOException ignored) {
            }
            TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 6);
            showErrorDialog(R.string.error_writing_to_storage);
            return false;
        }
        try (BufferedOutputStream bos = new BufferedOutputStream(fos)) {
            bos.write(data);
            bos.flush();
            Toast.makeText(this, getString(R.string.export_success, path), Toast.LENGTH_LONG).show();
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Error writing certificate to storage", e);
            TelemetryStore.getInstance(this).recordEvent("UI-504", 2, 7);
            showErrorDialog(R.string.error_writing_to_storage);
            return false;
        }
    }

    private void showErrorDialog(int resourceId) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        mActiveDialog = new MaterialAlertDialogBuilder(this)
                .setMessage(resourceId)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener(dialog -> finish())
                .show();
    }
}
