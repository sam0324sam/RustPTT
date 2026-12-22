package se.lublin.mumla.app;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.LayoutRes;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import se.lublin.mumla.util.DisplayClarityHelper;

/**
 * Base activity enforcing G393 low-resolution display clarity (Cubic-11 pixel font,
 * fontScale adjustment, high-contrast theme, and Skia software rendering to prevent
 * Adreno 304 HWUI stride corruption).
 */
public abstract class BaseClarityActivity extends AppCompatActivity {

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(DisplayClarityHelper.wrapContext(newBase));
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        DisplayClarityHelper.applyActivityTheme(this);
        super.onCreate(savedInstanceState);
        DisplayClarityHelper.applySafeRendering(this);
    }

    @Override
    public void setContentView(@LayoutRes int layoutResID) {
        super.setContentView(layoutResID);
        DisplayClarityHelper.applySafeRendering(this);
    }

    @Override
    public void setContentView(View view) {
        super.setContentView(view);
        DisplayClarityHelper.applySafeRendering(this);
    }

    @Override
    public void setContentView(View view, ViewGroup.LayoutParams params) {
        super.setContentView(view, params);
        DisplayClarityHelper.applySafeRendering(this);
    }
}
