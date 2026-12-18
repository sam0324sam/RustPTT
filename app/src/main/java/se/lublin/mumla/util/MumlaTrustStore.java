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

package se.lublin.mumla.util;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;

/**
 * Trust store persistence with guaranteed stream closure and atomic temp-file swap.
 */
public class MumlaTrustStore {

    private static final String STORE_FILE = "mumla-store.bks";
    private static final String STORE_TMP_FILE = "mumla-store.bks.tmp";
    private static final String STORE_PASS = "";
    private static final String STORE_FORMAT = "BKS";

    public static KeyStore getTrustStore(Context context)
            throws CertificateException, NoSuchAlgorithmException, IOException, KeyStoreException {
        KeyStore store = KeyStore.getInstance(STORE_FORMAT);
        try (FileInputStream fis = context.openFileInput(STORE_FILE)) {
            store.load(fis, STORE_PASS.toCharArray());
        } catch (FileNotFoundException e) {
            store.load(null, null);
        }
        return store;
    }

    public static void saveTrustStore(Context context, KeyStore store)
            throws IOException, CertificateException, NoSuchAlgorithmException, KeyStoreException {
        File dir = context.getFilesDir();
        File tmpFile = new File(dir, STORE_TMP_FILE);
        File targetFile = new File(dir, STORE_FILE);
        // Serialize to memory first: BouncyCastle's BKS store() closes the stream it is given,
        // so syncing the file descriptor afterwards failed with SyncFailedException and no new
        // certificate could ever be trusted.
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        store.store(buffer, STORE_PASS.toCharArray());
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                fos.write(buffer.toByteArray());
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmpFile.renameTo(targetFile)) {
                if (targetFile.exists() && !targetFile.delete()) {
                    throw new IOException("Failed to replace existing trust store file");
                }
                if (!tmpFile.renameTo(targetFile)) {
                    throw new IOException("Failed to atomically rename trust store temp file");
                }
            }
            committed = true;
        } finally {
            if (!committed && tmpFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
            }
        }
    }

    public static void clearTrustStore(Context context) {
        context.deleteFile(STORE_FILE);
        context.deleteFile(STORE_TMP_FILE);
    }

    public static String getTrustStorePath(Context context) {
        File trustPath = new File(context.getFilesDir(), STORE_FILE);
        if (trustPath.exists()) return trustPath.getAbsolutePath();
        return null;
    }

    public static String getTrustStoreFormat() {
        return STORE_FORMAT;
    }

    public static String getTrustStorePassword() {
        return STORE_PASS;
    }
}
