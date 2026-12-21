/*
 * Copyright (C) 2014 Andrew Comminos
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

import android.app.Activity;
import android.content.Context;
import android.os.AsyncTask;
import android.util.Log;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import se.lublin.humla.net.HumlaCertificateGenerator;
import se.lublin.mumla.R;
import se.lublin.mumla.db.DatabaseCertificate;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.telemetry.TelemetryStore;

public class MumlaCertificateGenerateTask extends AsyncTask<Void, Void, DatabaseCertificate> {
    private static final String TAG = MumlaCertificateGenerateTask.class.getName();
    private static final String DATE_FORMAT = "yyyy-MM-dd-HH-mm-ss";

    private final Context mAppContext;
    private final WeakReference<Context> mUiContextRef;
    private AlertDialog mLoadingDialog;

    public MumlaCertificateGenerateTask(Context context) {
        mAppContext = context.getApplicationContext();
        mUiContextRef = new WeakReference<>(context);
    }

    private boolean isUiAlive(Context uiContext) {
        if (uiContext == null) {
            return false;
        }
        if (uiContext instanceof Activity) {
            Activity activity = (Activity) uiContext;
            return !activity.isFinishing() && !activity.isDestroyed();
        }
        return true;
    }

    public void dismissDialogSafely() {
        if (mLoadingDialog != null) {
            try {
                if (mLoadingDialog.isShowing()) {
                    mLoadingDialog.dismiss();
                }
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Dialog window already detached", e);
            }
            mLoadingDialog = null;
        }
    }

    @Override
    protected void onPreExecute() {
        super.onPreExecute();
        Context uiContext = mUiContextRef.get();
        if (!isUiAlive(uiContext)) {
            return;
        }
        mLoadingDialog = new MaterialAlertDialogBuilder(uiContext)
                .setTitle(R.string.generateCertProgress)
                .setView(R.layout.dialog_progress)
                .setCancelable(false)
                .create();
        mLoadingDialog.show();
    }

    @Override
    protected DatabaseCertificate doInBackground(Void... params) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            HumlaCertificateGenerator.generateCertificate(baos);

            SimpleDateFormat dateFormat = new SimpleDateFormat(DATE_FORMAT, Locale.getDefault());
            String fileName = mAppContext.getString(R.string.certificate_export_format, dateFormat.format(new Date()));

            MumlaDatabase database = MumlaSQLiteDatabase.getInstance(mAppContext);
            return database.addCertificate(fileName, baos.toByteArray());
        } catch (Exception e) {
            Log.w(TAG, "Failed to generate certificate", e);
            TelemetryStore.getInstance(mAppContext).recordEvent("UI-504", 3, 0);
            return null;
        }
    }

    @Override
    protected void onPostExecute(DatabaseCertificate result) {
        super.onPostExecute(result);
        dismissDialogSafely();
        if (result == null) {
            Toast.makeText(mAppContext, R.string.generateCertFailure, Toast.LENGTH_SHORT).show();
        }
    }
}
