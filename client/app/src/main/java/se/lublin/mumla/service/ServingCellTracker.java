package se.lublin.mumla.service;

import android.annotation.SuppressLint;
import android.telephony.CellIdentityCdma;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.TelephonyManager;

import java.util.List;

/**
 * Serving-cell changes as a free motion hint for a radio without motion sensors (G393): moving to a
 * cell not seen in the last two means the user is probably walking somewhere, e.g. out of a lodge,
 * so an indoor GPS backoff should end. Flapping between two neighbouring cells while sitting still
 * counts only once.
 */
final class ServingCellTracker {
    private String mCurrent;
    private String mPrevious;

    /** @return true when {@code cell} is new (not the current or the previous one); the first cell only seeds. */
    boolean onServingCell(String cell) {
        if (cell == null || cell.isEmpty() || cell.equals(mCurrent)) return false;
        boolean seeded = mCurrent != null;
        boolean novel = seeded && !cell.equals(mPrevious);
        mPrevious = mCurrent;
        mCurrent = cell;
        return novel;
    }

    /** Key of the registered (serving) cell, or null. Blocking modem query: call off the main thread. */
    @SuppressLint("MissingPermission")
    static String queryServingCell(TelephonyManager tm) {
        if (tm == null) return null;
        List<CellInfo> cells;
        try {
            cells = tm.getAllCellInfo();
        } catch (SecurityException | IllegalStateException e) {
            return null;
        }
        if (cells == null) return null;
        for (CellInfo info : cells) {
            if (info == null || !info.isRegistered()) continue;
            String key = cellKey(info);
            if (key != null) return key;
        }
        return null;
    }

    private static String cellKey(CellInfo info) {
        if (info instanceof CellInfoLte) {
            CellIdentityLte id = ((CellInfoLte) info).getCellIdentity();
            return valid(id.getCi()) ? "L:" + id.getTac() + ":" + id.getCi() : null;
        }
        if (info instanceof CellInfoWcdma) {
            CellIdentityWcdma id = ((CellInfoWcdma) info).getCellIdentity();
            return valid(id.getCid()) ? "W:" + id.getLac() + ":" + id.getCid() : null;
        }
        if (info instanceof CellInfoGsm) {
            CellIdentityGsm id = ((CellInfoGsm) info).getCellIdentity();
            return valid(id.getCid()) ? "G:" + id.getLac() + ":" + id.getCid() : null;
        }
        if (info instanceof CellInfoCdma) {
            CellIdentityCdma id = ((CellInfoCdma) info).getCellIdentity();
            return valid(id.getBasestationId()) ? "C:" + id.getNetworkId() + ":" + id.getBasestationId() : null;
        }
        return null;
    }

    private static boolean valid(int id) {
        return id > 0 && id != Integer.MAX_VALUE;
    }
}
