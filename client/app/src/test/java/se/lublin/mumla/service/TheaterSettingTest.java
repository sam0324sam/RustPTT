
package se.lublin.mumla.service;

import static android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TheaterSettingTest {
    private static final String WANTED = "android.permission.WRITE_SECURE_SETTINGS";
    private static final String OTHER = "android.permission.INTERNET";
    private static final int NOT_GRANTED = 1;
    private static final int GRANTED = NOT_GRANTED | REQUESTED_PERMISSION_GRANTED;

    @Test
    public void allowedOnceGrantedOverAdb() {
        assertTrue(TheaterSetting.isGranted(
                new String[]{OTHER, WANTED}, new int[]{NOT_GRANTED, GRANTED}));
    }

    @Test
    public void anotherPermissionBeingGrantedIsNotEnough() {
        assertFalse(TheaterSetting.isGranted(
                new String[]{OTHER, WANTED}, new int[]{GRANTED, NOT_GRANTED}));
    }

    @Test
    public void aPackageWithoutPermissionsIsNotAllowed() {
        assertFalse(TheaterSetting.isGranted(null, null));
    }
}
