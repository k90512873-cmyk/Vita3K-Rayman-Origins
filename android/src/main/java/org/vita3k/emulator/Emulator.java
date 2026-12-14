package org.vita3k.emulator;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.view.Surface;
import android.view.ViewGroup;

import androidx.annotation.Keep;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;
import androidx.documentfile.provider.DocumentFile;

import com.jakewharton.processphoenix.ProcessPhoenix;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;
import org.vita3k.emulator.overlay.InputOverlay;

public class Emulator extends SDLActivity
{
    private String currentGameId = "";
    private EmuSurface mSurface;
    private boolean isSetupMode = false;

    private static final String CUSTOM_DATA_FOLDER_NAME = "Rayman_Origins_EXCLUSIVE";
    private static final int INITIAL_STORAGE_PERMISSION_CODE = 548;
    private static final int PICK_FIRMWARE_CODE = 549;
    private static final int PICK_GAME_CODE = 550;

    // Разрешённые Title ID исключительно для Rayman Origins (USA, EUR, JPN, ASIA)
    private static final List<String> ALLOWED_RAYMAN_IDS = Arrays.asList(
            "PCSE00053", "PCSB00079", "PCSG00055", "PCSH00018", "PCSF00021"
    );

    public InputOverlay getmOverlay() {
        return mSurface.getmOverlay();
    }

    @Keep
    public void setCurrentGameId(String gameId){
        currentGameId = gameId;
    }

    private File getCustomPrefDir() {
        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(downloadsDir, CUSTOM_DATA_FOLDER_NAME);
    }

    private boolean isFirmwareInstalled() {
        File customDir = getCustomPrefDir();
        File sysExternal = new File(customDir, "vs0/sys/external");
        File[] files = sysExternal.listFiles();
        File fwFlag = new File(customDir, ".fw_installed");
        return fwFlag.exists() || (files != null && files.length > 5);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 1. Проверяем доступ ко всем файлам (Android 11+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            isSetupMode = true;
            super.onCreate(savedInstanceState);
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse("package:" + BuildConfig.APPLICATION_ID));
            startActivityForResult(intent, INITIAL_STORAGE_PERMISSION_CODE);
            return;
        }

        setupCustomStorageAndConfig();

        String[] customArgs = getIntent().getStringArrayExtra(APP_RESTART_PARAMETERS);
        boolean hasExplicitArgs = (customArgs != null && customArgs.length > 0);

        if (!hasExplicitArgs) {
            // 2. Если прошивка не установлена — показываем окно выбора PSVUPDAT.PUP / PSV2UPDAT.PUP
            if (!isFirmwareInstalled()) {
                isSetupMode = true;
                super.onCreate(savedInstanceState);
                showFirmwareSetupDialog();
                return;
            }

            // 3. Если Rayman Origins не установлена — показываем окно выбора .zip (NoNpDRM) или .vpk
            if (detectInstalledRaymanTitleId() == null) {
                isSetupMode = true;
                super.onCreate(savedInstanceState);
                showGameSetupDialog();
                return;
            }
        }

        isSetupMode = false;
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onResume() {
        if (isSetupMode) {
            try {
                super.onResume();
            } catch (Exception ignored) {}
            return;
        }
        super.onResume();
    }

    private void showFirmwareSetupDialog() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Установите Прошивку (PSVUPDAT.PUP, ...)")
                .setMessage("Здравствуйте! Укажите пожалуйста файлы прошивки PS Vita, PSVUPDAT.PUP, PSV2UPDAT.PUP")
                .setCancelable(false)
                .setNegativeButton("Выход", (dialog, which) -> {
                    finishAffinity();
                    System.exit(0);
                })
                .setPositiveButton("Выбрать файлы", (dialog, which) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    startActivityForResult(Intent.createChooser(intent, "Выберите PSVUPDAT.PUP и PSV2UPDAT.PUP"), PICK_FIRMWARE_CODE);
                })
                .show();
    }

    private void showGameSetupDialog() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Rayman Origins")
                .setMessage("укажите файл Rayman Origins в формате .zip (NoNpDRM) или .vpk, без этого файла и прошивки игра не запустится!")
                .setCancelable(false)
                .setNegativeButton("Выход", (dialog, which) -> {
                    finishAffinity();
                    System.exit(0);
                })
                .setPositiveButton("Выбрать файл", (dialog, which) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    startActivityForResult(Intent.createChooser(intent, "Выберите Rayman Origins (.zip или .vpk)"), PICK_GAME_CODE);
                })
                .show();
    }

    private void showErrorAndRetryDialog(String message, boolean isFirmware) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Ошибка проверки файла")
                .setMessage(message)
                .setCancelable(false)
                .setNegativeButton("Выход", (d, w) -> {
                    finishAffinity();
                    System.exit(0);
                })
                .setPositiveButton("Повторить", (d, w) -> {
                    if (isFirmware) showFirmwareSetupDialog();
                    else showGameSetupDialog();
                })
                .show();
    }

    private File copyUriToCacheFile(Uri uri, String fallbackName) {
        try {
            DocumentFile doc = DocumentFile.fromSingleUri(this, uri);
            String name = (doc != null && doc.getName() != null) ? doc.getName() : fallbackName;
            File outFile = new File(getCacheDir(), name);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(outFile)) {
                if (in == null) return null;
                byte[] buf = new byte[1024 * 1024];
                int len;
                while ((len = in.read(buf)) != -1) {
                    out.write(buf, 0, len);
                }
            }
            return outFile;
        } catch (Exception e) {
            return null;
        }
    }
      // Проверка, что архив .zip или .vpk является именно игрой Rayman Origins
    private boolean isValidRaymanArchive(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri);
             ZipInputStream zis = new ZipInputStream(is)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String entryName = entry.getName().replace("\\", "/");
                if (entryName.endsWith("sce_sys/param.sfo") || entryName.equals("param.sfo")) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = zis.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                    String sfoContent = new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
                    for (String allowedId : ALLOWED_RAYMAN_IDS) {
                        if (sfoContent.contains(allowedId)) {
                            return true;
                        }
                    }
                    return false;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void setupCustomStorageAndConfig() {
        try {
            File customDir = getCustomPrefDir();
            if (!customDir.exists()) {
                customDir.mkdirs();
            }

            String targetPrefPath = customDir.getAbsolutePath() + "/";

            File extVitaDir = new File(getExternalFilesDir(null), "vita");
            if (!extVitaDir.exists()) {
                extVitaDir.mkdirs();
            }
            patchConfigYamlPrefPath(new File(extVitaDir, "config.yml"), targetPrefPath);

            File intVitaDir = new File(getFilesDir(), "vita");
            if (intVitaDir.exists()) {
                patchConfigYamlPrefPath(new File(intVitaDir, "config.yml"), targetPrefPath);
            }
        } catch (Exception ignored) {
        }
    }

    private void patchConfigYamlPrefPath(File configFile, String targetPrefPath) {
        try {
            if (!configFile.exists()) {
                String initialYaml = "pref-path: " + targetPrefPath + "\n";
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(initialYaml.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }

            StringBuilder updatedContent = new StringBuilder();
            boolean prefPathFound = false;

            try (BufferedReader reader = new BufferedReader(new FileReader(configFile))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().startsWith("pref-path:")) {
                        updatedContent.append("pref-path: ").append(targetPrefPath).append("\n");
                        prefPathFound = true;
                    } else {
                        updatedContent.append(line).append("\n");
                    }
                }
            }

            if (!prefPathFound) {
                updatedContent.append("pref-path: ").append(targetPrefPath).append("\n");
            }

            try (FileOutputStream fos = new FileOutputStream(configFile)) {
                fos.write(updatedContent.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private String detectInstalledRaymanTitleId() {
        try {
            File appDir = new File(getCustomPrefDir(), "ux0/app");
            if (!appDir.exists() || !appDir.isDirectory()) return null;

            for (String id : ALLOWED_RAYMAN_IDS) {
                File gameFolder = new File(appDir, id);
                if (gameFolder.exists() && new File(gameFolder, "eboot.bin").exists()) {
                    return id;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {
                "Vita3K"
        };
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        mSurface = new EmuSurface(context);
        return mSurface;
    }

    @Override
    protected void setupLayout(ViewGroup layout){
        super.setupLayout(layout);
        layout.addView(getmOverlay());
    }

    static private final String APP_RESTART_PARAMETERS = "AppStartParameters";

    @Override
    protected String[] getArguments() {
        Intent intent = getIntent();

        String[] args = intent.getStringArrayExtra(APP_RESTART_PARAMETERS);
        if (args != null && args.length > 0) {
            return args;
        }

        String installedTitleId = detectInstalledRaymanTitleId();
        if (installedTitleId != null && !installedTitleId.isEmpty()) {
            return new String[]{"-r", installedTitleId};
        }

        return new String[]{};
    }

    @Override
    protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);

        if(intent.getAction() != null && intent.getAction().startsWith("LAUNCH_")){
            String game_id = intent.getAction().substring(7);
            if(!game_id.equals(currentGameId))
                ProcessPhoenix.triggerRebirth(getContext(), intent);
        }
    }

    @Keep
    public void restartApp(String app_path, String exec_path, String exec_args){
        ArrayList<String> args = new ArrayList<>();

        args.add("-a");
        args.add("true");
        if(!app_path.isEmpty()){
            args.add("-r");
            args.add(app_path);

            if(!exec_path.isEmpty()){
                args.add("--self");
                args.add(exec_path);

                if(!exec_args.isEmpty()){
                    args.add("--app-args");
                    args.add(exec_args);
                }
            }
        }

        Intent restart_intent = new Intent(getContext(), Emulator.class);
        restart_intent.putExtra(APP_RESTART_PARAMETERS, args.toArray(new String[]{}));
        ProcessPhoenix.triggerRebirth(getContext(), restart_intent);
    }

    static final int FILE_DIALOG_CODE = 545;
    static final int FOLDER_DIALOG_CODE = 546;
    static final int STORAGE_MANAGER_DIALOG_CODE = 547;

    @Keep
    public void showFileDialog() {
        Intent intent = new Intent()
                .setType("*/*")
                .setAction(Intent.ACTION_GET_CONTENT)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true);

        intent = Intent.createChooser(intent, "Choose a file");
        startActivityForResult(intent, FILE_DIALOG_CODE);
    }

    private boolean isStorageManagerEnabled(){
        return (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) && Environment.isExternalStorageManager();
    }

    @Keep
    public void showFolderDialog() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || isStorageManagerEnabled()) {
            Intent intent = new Intent()
                    .setAction(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(Intent.EXTRA_LOCAL_ONLY, true);

            intent = Intent.createChooser(intent, "Choose a folder");
            startActivityForResult(intent, FOLDER_DIALOG_CODE);
        } else {
            Intent intent = new Intent()
                    .setAction(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:" + BuildConfig.APPLICATION_ID));

            startActivityForResult(intent, STORAGE_MANAGER_DIALOG_CODE);
        }
    }

    private File getFileFromUri(Uri uri){
        try {
            InputStream inputStream = getContentResolver().openInputStream(uri);
            File tempFile = File.createTempFile("vita3ktemp", ".bin");
            tempFile.deleteOnExit();

            FileOutputStream outStream = new FileOutputStream(tempFile);
            byte[] buffer = new byte[1024 * 1024];
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                outStream.write(buffer, 0, bytesRead);
            }
            outStream.close();
            inputStream.close();

            return tempFile;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == INITIAL_STORAGE_PERMISSION_CODE) {
            setupCustomStorageAndConfig();
            ProcessPhoenix.triggerRebirth(getContext());
            return;
        }

        // Обработка выбора файлов прошивки (PSVUPDAT.PUP, PSV2UPDAT.PUP)
        if (requestCode == PICK_FIRMWARE_CODE) {
            if (resultCode != RESULT_OK || data == null) {
                showFirmwareSetupDialog();
                return;
            }
            ArrayList<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                ClipData clipData = data.getClipData();
                for (int i = 0; i < clipData.getItemCount(); i++) {
                    uris.add(clipData.getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }

            ArrayList<String> installArgs = new ArrayList<>();
            for (int i = 0; i < uris.size(); i++) {
                DocumentFile doc = DocumentFile.fromSingleUri(this, uris.get(i));
                String fileName = (doc != null && doc.getName() != null) ? doc.getName().toUpperCase() : "";
                if (!fileName.endsWith(".PUP")) {
                    showErrorAndRetryDialog("Выбран неверный файл! Укажите файлы прошивки в формате .PUP (PSVUPDAT.PUP и PSV2UPDAT.PUP).", true);
                    return;
                }
                File copied = copyUriToCacheFile(uris.get(i), "FW_" + i + ".PUP");
                if (copied != null) {
                    installArgs.add("-f");
                    installArgs.add(copied.getAbsolutePath());
                }
            }

            if (installArgs.isEmpty()) {
                showFirmwareSetupDialog();
                return;
            }

            try {
                new File(getCustomPrefDir(), ".fw_installed").createNewFile();
            } catch (IOException ignored) {}

            Intent restartIntent = new Intent(getContext(), Emulator.class);
            restartIntent.putExtra(APP_RESTART_PARAMETERS, installArgs.toArray(new String[0]));
            ProcessPhoenix.triggerRebirth(getContext(), restartIntent);
            return;
        }

        // Обработка выбора файла игры (.zip NoNpDRM или .vpk) с блокировкой посторонних игр
        if (requestCode == PICK_GAME_CODE) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                showGameSetupDialog();
                return;
            }
            Uri gameUri = data.getData();
            DocumentFile doc = DocumentFile.fromSingleUri(this, gameUri);
            String fileName = (doc != null && doc.getName() != null) ? doc.getName().toLowerCase() : "";

            if (!fileName.endsWith(".zip") && !fileName.endsWith(".vpk")) {
                showErrorAndRetryDialog("Неверный формат! Выберите файл Rayman Origins в формате .zip (NoNpDRM) или .vpk.", false);
                return;
            }

            if (!isValidRaymanArchive(gameUri)) {
                showErrorAndRetryDialog("Блокировка импорта: выбранный файл не является игрой Rayman Origins! Укажите образ Rayman Origins.", false);
                return;
            }

            File copiedGame = copyUriToCacheFile(gameUri, fileName.endsWith(".vpk") ? "rayman.vpk" : "rayman.zip");
            if (copiedGame == null) {
                showErrorAndRetryDialog("Не удалось прочитать файл игры из памяти устройства.", false);
                return;
            }

            Intent restartIntent = new Intent(getContext(), Emulator.class);
            restartIntent.putExtra(APP_RESTART_PARAMETERS, new String[]{"-f", copiedGame.getAbsolutePath()});
            ProcessPhoenix.triggerRebirth(getContext(), restartIntent);
            return;
        }

        if(requestCode == FILE_DIALOG_CODE){
            String result_path = "";
            int result_fd = -1;
            if(resultCode == RESULT_OK){
                Uri result_uri = data.getData();
                try (AssetFileDescriptor asset_fd = getContentResolver().openAssetFileDescriptor(result_uri, "r")){
                    if(asset_fd.getLength() >= 4*1024) {
                        try (ParcelFileDescriptor file_descr = getContentResolver().openFileDescriptor(result_uri, "r")) {
                            result_fd = file_descr.detachFd();
                            result_path = result_uri.toString();
                            result_path = Os.readlink("/proc/self/fd/" + result_fd);
                        }
                    } else {
                        File f = getFileFromUri(result_uri);
                        result_path = f.getAbsolutePath();
                    }
                } catch (ErrnoException | IOException e) {
                }
            }
            filedialogReturn(result_path, result_fd);
        } else if(requestCode == FOLDER_DIALOG_CODE){
            String result_path = "";
            if(resultCode == RESULT_OK){
                Uri result_uri = data.getData();
                DocumentFile tree = DocumentFile.fromTreeUri(getApplicationContext(), result_uri);
                try(ParcelFileDescriptor file_descr = getContentResolver().openFileDescriptor(tree.getUri(), "r")) {
                    int result_fd = file_descr.getFd();

                    result_path = Os.readlink("/proc/self/fd/" + result_fd);
                    if(result_path.startsWith("/mnt/user/")){
                        result_path = result_path.substring("/mnt/user/".length());
                        result_path = "/storage" + result_path.substring(result_path.indexOf('/'));
                    }
                } catch (ErrnoException | IOException e) {
                }
            }
            filedialogReturn(result_path, 0);
        } else if (requestCode == STORAGE_MANAGER_DIALOG_CODE) {
            if (isStorageManagerEnabled()) {
                showFolderDialog();
            } else {
                filedialogReturn("", -1);
            }
        }
    }

    @Keep
    public void setControllerOverlayState(int overlay_mask, boolean edit, boolean reset){
        getmOverlay().setState(overlay_mask);
        getmOverlay().setIsInEditMode(edit);

        if(reset)
            getmOverlay().resetButtonPlacement();
    }

    @Keep
    public void setControllerOverlayScale(float scale){
        getmOverlay().setScale(scale);
    }

    @Keep
    public void setControllerOverlayOpacity(int opacity){
        getmOverlay().setOpacity(opacity);
    }

    @Keep
    public boolean createShortcut(String game_id, String game_name){
        if(!ShortcutManagerCompat.isRequestPinShortcutSupported(getContext()))
            return false;

        File src_icon = new File(getCustomPrefDir(), "ux0/app/" + game_id + "/sce_sys/icon0.png");
        Bitmap icon;
        if(src_icon.exists())
            icon = BitmapFactory.decodeFile(src_icon.getPath());
        else
            icon = BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher);

        Intent game_intent = new Intent(getContext(), Emulator.class);
        ArrayList<String> args = new ArrayList<String>();
        args.add("-r");
        args.add(game_id);
        game_intent.putExtra(APP_RESTART_PARAMETERS, args.toArray(new String[]{}));
        game_intent.setAction("LAUNCH_" + game_id);

        ShortcutInfoCompat shortcut = new ShortcutInfoCompat.Builder(getContext(), game_id)
                .setShortLabel(game_name)
                .setLongLabel(game_name)
                .setIcon(IconCompat.createWithBitmap(icon))
                .setIntent(game_intent)
                .build();
        ShortcutManagerCompat.requestPinShortcut(getContext(), shortcut, null);

        return true;
    }

    @Keep
    public boolean isDefaultOrientationLandscape() {
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        return rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180;
    }

    public native void filedialogReturn(String result_path, int result_fd);
  }
