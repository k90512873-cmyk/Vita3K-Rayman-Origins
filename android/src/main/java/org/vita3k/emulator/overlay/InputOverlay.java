/*
 * Copyright 2013 Dolphin Emulator Project
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

package org.vita3k.emulator.overlay;

import org.libsdl.app.SDL;
import org.vita3k.emulator.Emulator;
import org.vita3k.emulator.R;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Environment;
import android.preference.PreferenceManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.View.OnTouchListener;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

public final class InputOverlay extends SurfaceView implements OnTouchListener
{
  public final static int OVERLAY_MASK_BASIC = 1;
  public final static int OVERLAY_MASK_L2R2 = 2;
  public final static int OVERLAY_MASK_TOUCH_SCREEN_SWITCH = 4;

  public final static int BUTTON_CUSTOM_SETTINGS = 999;

  private final Set<InputOverlayDrawableButton> overlayButtons = new HashSet<>();
  private final Set<InputOverlayDrawableDpad> overlayDpads = new HashSet<>();
  private final Set<InputOverlayDrawableJoystick> overlayJoysticks = new HashSet<>();

  private Rect mSurfacePosition = null;

  private int mOverlayMask = 0;
  private boolean mIsInEditMode = false;
  private InputOverlayDrawableButton mButtonBeingConfigured;
  private InputOverlayDrawableDpad mDpadBeingConfigured;
  private InputOverlayDrawableJoystick mJoystickBeingConfigured;
  private static float mGlobalScale = 1.0f;
  private static int mGlobalOpacity = 100;

  private boolean mShowingOverlay = true;
  private final SharedPreferences mPreferences;

  public static Bitmap resizeBitmap(Context context, Bitmap bitmap, float scale)
  {
    DisplayMetrics dm = context.getResources().getDisplayMetrics();
    int minDimension = Math.min(dm.widthPixels, dm.heightPixels);

    int targetWidth = Math.max(1, (int) (minDimension * scale));
    float aspect = (float) bitmap.getHeight() / Math.max(1, bitmap.getWidth());
    int targetHeight = Math.max(1, (int) (targetWidth * aspect));

    return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true);
  }

  public InputOverlay(Context context)
  {
    super(context);

    mPreferences = PreferenceManager.getDefaultSharedPreferences(getContext());
    if (!mPreferences.getBoolean("LimeOverlayInit_v1", false))
      defaultOverlay();

    setWillNotDraw(false);
    requestFocus();
    refreshControls();
  }

  public void tick(){
  }

  public void setState(int overlay_mask){
    boolean was_showing = mOverlayMask != 0;
    if(mOverlayMask != overlay_mask){
      mOverlayMask = overlay_mask;
      invalidate();
    }

    mShowingOverlay = true;

    boolean is_showing = overlay_mask != 0;
    if(is_showing == was_showing)
      return;

    if(is_showing){
      attachController();
    } else {
      detachController();
    }

    invalidate();
  }

  public void setSurfacePosition(Rect rect)
  {
    mSurfacePosition = rect;
  }

  @Override
  public void draw(Canvas canvas)
  {
    super.draw(canvas);

    if(mOverlayMask == 0 || !mShowingOverlay)
      return;

    for (InputOverlayDrawableButton button : overlayButtons)
    {
      if((button.getRole() & mOverlayMask) == 0)
        continue;

      button.draw(canvas);
    }

    for (InputOverlayDrawableJoystick joystick : overlayJoysticks)
    {
      joystick.draw(canvas);
    }
  }
    @Override
  public boolean onTouch(View v, MotionEvent event)
  {
    if(mOverlayMask == 0)
      return false;

    if (isInEditMode())
    {
      return onTouchWhileEditing(event);
    }

    int action = event.getActionMasked();
    boolean firstPointer = action != MotionEvent.ACTION_POINTER_DOWN &&
            action != MotionEvent.ACTION_POINTER_UP;
    int pointerIndex = firstPointer ? 0 : event.getActionIndex();
    boolean concerned = false;

    for (InputOverlayDrawableButton button : overlayButtons)
    {
      if((button.getRole() & mOverlayMask) == 0)
        continue;

      switch (action)
      {
        case MotionEvent.ACTION_DOWN:
        case MotionEvent.ACTION_POINTER_DOWN:
          if (button.getBounds()
                  .contains((int) event.getX(pointerIndex), (int) event.getY(pointerIndex)))
          {
            button.setPressedState(true);
            button.setTrackId(event.getPointerId(pointerIndex));
            concerned = true;

            if (button.getLegacyId() == BUTTON_CUSTOM_SETTINGS) {
              showCustomSettingsPopup();
            } else if(button.getRole() == OVERLAY_MASK_TOUCH_SCREEN_SWITCH) {
              setTouchState(button.getPressed());
            } else {
              setButton(button.getControl(), true);
            }
          }
          break;
        case MotionEvent.ACTION_UP:
        case MotionEvent.ACTION_POINTER_UP:
          if (button.getTrackId() == event.getPointerId(pointerIndex))
          {
            button.setPressedState(false);
            if(button.getLegacyId() != BUTTON_CUSTOM_SETTINGS &&
               button.getRole() != OVERLAY_MASK_TOUCH_SCREEN_SWITCH) {
              setButton(button.getControl(), false);
            }

            button.setTrackId(-1);
            concerned = true;
          }
          break;
      }
    }

    for (InputOverlayDrawableJoystick joystick : overlayJoysticks)
    {
      if (joystick.TrackEvent(event))
      {
        concerned = true;
        
        int joyX = Math.round(joystick.getX() * (1 << 15));
        joyX = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, joyX));
        int joyY = Math.round(joystick.getY() * (1 << 15));
        joyY = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, joyY));
        setAxis(joystick.getXControl(), (short)joyX);
        setAxis(joystick.getYControl(), (short)joyY);
      }
    }

    if(concerned)
      invalidate();

    return concerned;
  }

  private void showCustomSettingsPopup() {
    Context ctx = getContext();
    if (!(ctx instanceof Activity)) return;

    ((Activity) ctx).runOnUiThread(() -> {
      String[] options = new String[]{
          "Рендер: Vulkan (Быстрый)",
          "Рендер: OpenGL (Совместимый)",
          "Экран: Во весь экран (Растянуть)",
          "Экран: Оригинальный 16:9",
          "Сбросить позиции кнопок"
      };

      new AlertDialog.Builder(ctx)
          .setTitle("Настройки Rayman Origins")
          .setItems(options, (dialog, which) -> {
            switch (which) {
              case 0:
                updateYamlSetting("backend-renderer:", "Vulkan");
                Toast.makeText(ctx, "Выбран Vulkan (перезапустите игру для применения)", Toast.LENGTH_SHORT).show();
                break;
              case 1:
                updateYamlSetting("backend-renderer:", "OpenGL");
                Toast.makeText(ctx, "Выбран OpenGL (перезапустите игру для применения)", Toast.LENGTH_SHORT).show();
                break;
              case 2:
                updateYamlSetting("stretch-the-display-area:", "true");
                Toast.makeText(ctx, "Режим: Во весь экран", Toast.LENGTH_SHORT).show();
                break;
              case 3:
                updateYamlSetting("stretch-the-display-area:", "false");
                Toast.makeText(ctx, "Режим: 16:9 без растяжения", Toast.LENGTH_SHORT).show();
                break;
              case 4:
                resetButtonPlacement();
                Toast.makeText(ctx, "Позиции кнопок сброшены", Toast.LENGTH_SHORT).show();
                break;
            }
          })
          .setNegativeButton("Закрыть", null)
          .show();
    });
  }

  private void updateYamlSetting(String key, String value) {
    try {
      File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
      File customConfig = new File(downloadsDir, "Rayman_Origins_EXCLUSIVE/config.yml");
      File extConfig = new File(getContext().getExternalFilesDir(null), "vita/config.yml");

      File[] targets = new File[]{customConfig, extConfig};
      for (File cfg : targets) {
        if (!cfg.exists()) continue;

        StringBuilder sb = new StringBuilder();
        boolean found = false;
        try (BufferedReader br = new BufferedReader(new FileReader(cfg))) {
          String line;
          while ((line = br.readLine()) != null) {
            if (line.trim().startsWith(key)) {
              sb.append(key).append(" ").append(value).append("\n");
              found = true;
            } else {
              sb.append(line).append("\n");
            }
          }
        }
        if (!found) {
          sb.append(key).append(" ").append(value).append("\n");
        }
        try (FileOutputStream fos = new FileOutputStream(cfg)) {
          fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
      }
    } catch (Exception ignored) {
    }
                    }
    public boolean onTouchWhileEditing(MotionEvent event)
  {
    int pointerIndex = event.getActionIndex();
    int fingerPositionX = (int) event.getX(pointerIndex);
    int fingerPositionY = (int) event.getY(pointerIndex);
    String orientation = "";
    boolean intersect = false;

    for (InputOverlayDrawableButton button : overlayButtons)
    {
      switch (event.getAction() & MotionEvent.ACTION_MASK)
      {
        case MotionEvent.ACTION_DOWN:
        case MotionEvent.ACTION_POINTER_DOWN:
          if (mButtonBeingConfigured == null &&
                  button.getBounds().contains(fingerPositionX, fingerPositionY))
          {
            mButtonBeingConfigured = button;
            mButtonBeingConfigured.onConfigureTouch(event);
            intersect = true;
          }
          break;
        case MotionEvent.ACTION_MOVE:
          if (mButtonBeingConfigured != null)
          {
            mButtonBeingConfigured.onConfigureTouch(event);
            invalidate();
            return true;
          }
          break;
        case MotionEvent.ACTION_UP:
        case MotionEvent.ACTION_POINTER_UP:
          if (mButtonBeingConfigured == button)
          {
            saveControlPosition(mButtonBeingConfigured.getLegacyId(),
                    mButtonBeingConfigured.getBounds().left,
                    mButtonBeingConfigured.getBounds().top, orientation);
            mButtonBeingConfigured = null;
            intersect = true;
          }
          break;
      }
    }

    for (InputOverlayDrawableJoystick joystick : overlayJoysticks)
    {
      switch (event.getAction())
      {
        case MotionEvent.ACTION_DOWN:
        case MotionEvent.ACTION_POINTER_DOWN:
          if (mJoystickBeingConfigured == null &&
                  joystick.getBounds().contains(fingerPositionX, fingerPositionY))
          {
            mJoystickBeingConfigured = joystick;
            mJoystickBeingConfigured.onConfigureTouch(event);
            intersect = true;
          }
          break;
        case MotionEvent.ACTION_MOVE:
          if (mJoystickBeingConfigured != null)
          {
            mJoystickBeingConfigured.onConfigureTouch(event);
            invalidate();
            intersect = true;
          }
          break;
        case MotionEvent.ACTION_UP:
        case MotionEvent.ACTION_POINTER_UP:
          if (mJoystickBeingConfigured != null)
          {
            saveControlPosition(mJoystickBeingConfigured.getLegacyId(),
                    mJoystickBeingConfigured.getBounds().left,
                    mJoystickBeingConfigured.getBounds().top, orientation);
            mJoystickBeingConfigured = null;
            intersect = true;
          }
          break;
      }
    }

    return intersect;
  }

  public void onDestroy()
  {
  }

  private void addVitaOverlayControls(String orientation)
  {
      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_cross,
              R.drawable.lime_btn_cross, ButtonType.BUTTON_CROSS, ControlId.a,
              orientation, OVERLAY_MASK_BASIC));
    
      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_circle,
              R.drawable.lime_btn_circle, ButtonType.BUTTON_CIRCLE, ControlId.b,
              orientation, OVERLAY_MASK_BASIC));
    
      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_square,
              R.drawable.lime_btn_square, ButtonType.BUTTON_SQUARE, ControlId.x,
              orientation, OVERLAY_MASK_BASIC));
    
      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_triangle,
              R.drawable.lime_btn_triangle, ButtonType.BUTTON_TRIANGLE, ControlId.y,
              orientation, OVERLAY_MASK_BASIC));

      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_rl,
              R.drawable.lime_btn_rl, ButtonType.TRIGGER_R,
              ControlId.r1, orientation, OVERLAY_MASK_BASIC));
    
      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_pause,
              R.drawable.lime_btn_pause, ButtonType.BUTTON_START,
              ControlId.start, orientation, OVERLAY_MASK_BASIC));

      overlayButtons.add(initializeOverlayButton(getContext(), R.drawable.lime_btn_settings,
              R.drawable.lime_btn_settings, BUTTON_CUSTOM_SETTINGS,
              -1, orientation, OVERLAY_MASK_BASIC));
    
      overlayJoysticks.add(initializeOverlayJoystick(getContext(), R.drawable.lime_joy_bg,
              R.drawable.lime_joy_knob, R.drawable.lime_joy_knob,
              ButtonType.STICK_LEFT, ControlId.axis_left_x,
              ControlId.axis_left_y, orientation));
  }

  public void refreshControls()
  {
    overlayButtons.clear();
    overlayDpads.clear();
    overlayJoysticks.clear();

    addVitaOverlayControls("");
    invalidate();
  }

  public void resetButtonPlacement()
  {
    vitaDefaultOverlay();
    refreshControls();
  }

  public void setScale(float scale){
    if(scale != mGlobalScale){
      mGlobalScale = scale;
      refreshControls();
    }
  }

  public void setOpacity(int opacity){
    if(opacity != mGlobalOpacity){
      mGlobalOpacity = opacity;
      refreshControls();
    }
  }

  private void saveControlPosition(int sharedPrefsId, int x, int y, String orientation)
  {
    final SharedPreferences sPrefs = PreferenceManager.getDefaultSharedPreferences(getContext());
    SharedPreferences.Editor sPrefsEditor = sPrefs.edit();
    sPrefsEditor.putFloat(getXKey(sharedPrefsId, orientation), x);
    sPrefsEditor.putFloat(getYKey(sharedPrefsId, orientation), y);
    sPrefsEditor.apply();
  }

  private static String getKey(int sharedPrefsId, String orientation, String suffix)
  {
      return sharedPrefsId + orientation + suffix;
  }

  private static String getXKey(int sharedPrefsId, String orientation)
  {
    return getKey(sharedPrefsId, orientation, "-X");
  }

  private static String getYKey(int sharedPrefsId, String orientation)
  {
    return getKey(sharedPrefsId, orientation, "-Y");
  }

  private static InputOverlayDrawableButton initializeOverlayButton(Context context,
          int defaultResId, int pressedResId, int legacyId, int control, String orientation, int role)
  {
    final Resources res = context.getResources();
    final SharedPreferences sPrefs = PreferenceManager.getDefaultSharedPreferences(context);

    float scale = 0.155f;
    if (legacyId == ButtonType.TRIGGER_R) {
      scale = 0.25f;
    } else if (legacyId == ButtonType.BUTTON_START || legacyId == BUTTON_CUSTOM_SETTINGS) {
      scale = 0.13f;
    }

    scale *= mGlobalScale;

    final Bitmap defaultStateBitmap =
            resizeBitmap(context, BitmapFactory.decodeResource(res, defaultResId), scale);
    final Bitmap pressedStateBitmap =
            resizeBitmap(context, BitmapFactory.decodeResource(res, pressedResId), scale);
    final InputOverlayDrawableButton overlayDrawable =
            new InputOverlayDrawableButton(res, defaultStateBitmap, pressedStateBitmap, legacyId,
                    control, role);

    int drawableX = (int) sPrefs.getFloat(getXKey(legacyId, orientation), 0f);
    int drawableY = (int) sPrefs.getFloat(getYKey(legacyId, orientation), 0f);

    int width = overlayDrawable.getWidth();
    int height = overlayDrawable.getHeight();

    overlayDrawable.setBounds(drawableX, drawableY, drawableX + width, drawableY + height);
    overlayDrawable.setPosition(drawableX, drawableY);
    overlayDrawable.setOpacity((int) (mGlobalOpacity * 0.01 * 255));

    return overlayDrawable;
  }

  private static InputOverlayDrawableJoystick initializeOverlayJoystick(Context context,
          int resOuter, int defaultResInner, int pressedResInner, int legacyId, int xControl,
          int yControl, String orientation)
  {
    final Resources res = context.getResources();
    final SharedPreferences sPrefs = PreferenceManager.getDefaultSharedPreferences(context);

    float scale = 0.39f * mGlobalScale;

    final Bitmap bitmapOuter =
            resizeBitmap(context, BitmapFactory.decodeResource(res, resOuter), scale);
    final Bitmap bitmapInnerDefault = BitmapFactory.decodeResource(res, defaultResInner);
    final Bitmap bitmapInnerPressed = BitmapFactory.decodeResource(res, pressedResInner);

    int drawableX = (int) sPrefs.getFloat(getXKey(legacyId, orientation), 0f);
    int drawableY = (int) sPrefs.getFloat(getYKey(legacyId, orientation), 0f);

    float innerScale = 2.35f;

    int outerSize = bitmapOuter.getWidth();
    Rect outerRect = new Rect(drawableX, drawableY, drawableX + outerSize, drawableY + outerSize);
    Rect innerRect = new Rect(0, 0, (int) (outerSize / innerScale), (int) (outerSize / innerScale));

    final InputOverlayDrawableJoystick overlayDrawable =
            new InputOverlayDrawableJoystick(res, bitmapOuter, bitmapInnerDefault,
                    bitmapInnerPressed, outerRect, innerRect, legacyId, xControl, yControl);

    overlayDrawable.setPosition(drawableX, drawableY);
    overlayDrawable.setOpacity((int) (mGlobalOpacity * 0.01 * 255));

    return overlayDrawable;
  }

  public void setIsInEditMode(boolean isInEditMode)
  {
    mIsInEditMode = isInEditMode;
  }

  public boolean isInEditMode()
  {
    return mIsInEditMode;
  }

  private void defaultOverlay()
  {
    vitaDefaultOverlay();
    SharedPreferences.Editor sPrefsEditor = mPreferences.edit();
    sPrefsEditor.putBoolean("LimeOverlayInit_v1", true);
    sPrefsEditor.apply();
  }

  private void vitaDefaultOverlay()
  {
    SharedPreferences.Editor sPrefsEditor = mPreferences.edit();

    Display display = ((Activity) getContext()).getWindowManager().getDefaultDisplay();
    DisplayMetrics outMetrics = new DisplayMetrics();
    display.getMetrics(outMetrics);
    float maxX = outMetrics.heightPixels;
    float maxY = outMetrics.widthPixels;
    if (maxY > maxX)
    {
      float tmp = maxX;
      maxX = maxY;
      maxY = tmp;
    }

    sPrefsEditor.putFloat(ButtonType.STICK_LEFT + "-X", 0.015f * maxX);
    sPrefsEditor.putFloat(ButtonType.STICK_LEFT + "-Y", 0.56f * maxY);

    sPrefsEditor.putFloat(ButtonType.TRIGGER_R + "-X", 0.025f * maxX);
    sPrefsEditor.putFloat(ButtonType.TRIGGER_R + "-Y", 0.02f * maxY);

    sPrefsEditor.putFloat(ButtonType.BUTTON_START + "-X", 0.850f * maxX);
    sPrefsEditor.putFloat(ButtonType.BUTTON_START + "-Y", 0.025f * maxY);

    sPrefsEditor.putFloat(BUTTON_CUSTOM_SETTINGS + "-X", 0.922f * maxX);
    sPrefsEditor.putFloat(BUTTON_CUSTOM_SETTINGS + "-Y", 0.025f * maxY);

    sPrefsEditor.putFloat(ButtonType.BUTTON_TRIANGLE + "-X", 0.860f * maxX);
    sPrefsEditor.putFloat(ButtonType.BUTTON_TRIANGLE + "-Y", 0.565f * maxY);

    sPrefsEditor.putFloat(ButtonType.BUTTON_SQUARE + "-X", 0.800f * maxX);
    sPrefsEditor.putFloat(ButtonType.BUTTON_SQUARE + "-Y", 0.695f * maxY);

    sPrefsEditor.putFloat(ButtonType.BUTTON_CIRCLE + "-X", 0.920f * maxX);
    sPrefsEditor.putFloat(ButtonType.BUTTON_CIRCLE + "-Y", 0.695f * maxY);

    sPrefsEditor.putFloat(ButtonType.BUTTON_CROSS + "-X", 0.860f * maxX);
    sPrefsEditor.putFloat(ButtonType.BUTTON_CROSS + "-Y", 0.825f * maxY);

    sPrefsEditor.commit();
  }

  public native void attachController();
  public native void detachController();
  public native void setAxis(int axis, short value);
  public native void setButton(int button, boolean value);
  public native void setTouchState(boolean is_back);

  public static final class ButtonType
  {
    public static final int BUTTON_CROSS = 0;
    public static final int BUTTON_CIRCLE = 1;
    public static final int BUTTON_SQUARE = 2;
    public static final int BUTTON_TRIANGLE = 3;
    public static final int BUTTON_SELECT = 4;
    public static final int BUTTON_START = 5;
    public static final int DPAD_UP = 6;
    public static final int STICK_LEFT = 10;
    public static final int STICK_RIGHT = 15;
    public static final int TRIGGER_L = 20;
    public static final int TRIGGER_R = 21;
    public static final int TRIGGER_L2 = 22;
    public static final int TRIGGER_R2 = 23;
    public static final int BUTTON_TOUCH_SWITCH = 1024;
  }

  public static class ControlId {
    public static final int a = 0;
    public static final int b = 1;
    public static final int x = 2;
    public static final int y = 3;
    public static final int select = 4;
    public static final int guide = 5;
    public static final int start = 6;
    public static final int l1 = 9;
    public static final int r1 = 10;
    public static final int dup = 11;
    public static final int ddown = 12;
    public static final int dleft = 13;
    public static final int dright = 14;
    public static final int l2 = -4;
    public static final int r2 = -5;
    public static final int touch = 1024;
    public static final int axis_left_x = 0;
    public static final int axis_left_y = 1;
    public static final int axis_right_x = 2;
    public static final int axis_right_y = 3;
  }
}
