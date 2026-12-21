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
import android.content.DialogInterface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.app.BaseClarityActivity;
import se.lublin.mumla.app.UiBackgroundExecutor;
import se.lublin.mumla.db.DatabaseCertificate;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Created by andrew on 11/01/16.
 */
public class CertificateSelectActivity extends BaseClarityActivity implements DialogInterface.OnClickListener, DialogInterface.OnDismissListener {
    private static final String TAG = CertificateSelectActivity.class.getName();

    private List<ICertificateItem> mCertificates;
    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final Context appContext = getApplicationContext();
        final String noCertLabel = getString(R.string.no_certificate);
        UiBackgroundExecutor.execute(() -> {
            Settings settings = Settings.getInstance(appContext);
            List<ICertificateItem> items = new ArrayList<>();
            items.add(new NoCertificateItem(noCertLabel, settings));
            MumlaDatabase database = MumlaSQLiteDatabase.getInstance(appContext);
            try {
                for (DatabaseCertificate certificate : database.getCertificates()) {
                    items.add(new CertificateItem(certificate, settings));
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load certificates", e);
                TelemetryStore.getInstance(appContext).recordEvent("UI-504", 0, 0);
            }

            UiBackgroundExecutor.postMain(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                mCertificates = items;
                showCertificateSelectionDialog();
            });
        });
    }

    @Override
    protected void onDestroy() {
        if (mDialog != null && mDialog.isShowing()) {
            mDialog.setOnDismissListener(null);
            mDialog.dismiss();
        }
        mDialog = null;
        super.onDestroy();
    }

    @Override
    public void onClick(DialogInterface dialog, int which) {
        if (mCertificates != null && which >= 0 && which < mCertificates.size()) {
            ICertificateItem certificate = mCertificates.get(which);
            certificate.onActivate();
        }
        finish();
    }

    private void showCertificateSelectionDialog() {
        int defaultCertificatePosition = -1;
        for (int i = 0; i < mCertificates.size(); i++) {
            if (mCertificates.get(i).isDefault()) {
                defaultCertificatePosition = i;
                break;
            }
        }

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this);
        builder.setTitle(R.string.pref_certificate_title);
        ArrayAdapter<ICertificateItem> adapter = new ArrayAdapter<ICertificateItem>(this, android.R.layout.select_dialog_singlechoice, mCertificates) {
            @NonNull
            @Override
            public View getView(int position, View convertView, @NonNull ViewGroup parent) {
                View view = super.getView(position, convertView, parent);
                TextView textView = view.findViewById(android.R.id.text1);
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                return view;
            }
        };
        builder.setSingleChoiceItems(adapter, defaultCertificatePosition, this);
        builder.setNegativeButton(android.R.string.cancel, null);
        mDialog = builder.show();
        mDialog.setOnDismissListener(this);
    }

    @Override
    public void onDismiss(DialogInterface dialog) {
        finish();
    }

    private interface ICertificateItem {
        void onActivate();
        boolean isDefault();
    }

    private static class CertificateItem implements ICertificateItem {
        private final DatabaseCertificate mCertificate;
        private final Settings mSettings;

        public CertificateItem(DatabaseCertificate certificate, Settings settings) {
            mCertificate = certificate;
            mSettings = settings;
        }

        @Override
        public void onActivate() {
            mSettings.setDefaultCertificateId(mCertificate.getId());
        }

        @Override
        public boolean isDefault() {
            return mSettings.getDefaultCertificate() == mCertificate.getId();
        }

        @Override
        public String toString() {
            return mCertificate.getName();
        }
    }

    private static class NoCertificateItem implements ICertificateItem {
        private final String mText;
        private final Settings mSettings;

        public NoCertificateItem(String text, Settings settings) {
            mText = text;
            mSettings = settings;
        }

        @Override
        public void onActivate() {
            mSettings.disableCertificate();
        }

        @Override
        public boolean isDefault() {
            return !mSettings.isUsingCertificate();
        }

        @Override
        public String toString() {
            return mText;
        }
    }
}
