package org.vita3k.emulator;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;

import androidx.documentfile.provider.DocumentFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class SetupActivity extends Activity {

    private static final String CUSTOM_DATA_FOLDER_NAME = "Rayman_Origins_EXCLUSIVE";
    private static final int STORAGE_PERM_CODE = 601;
    private static final int PICK_FIRMWARE_CODE = 602;
    private static final int PICK_GAME_CODE = 603;

    private static final List<String> ALLOWED_RAYMAN_IDS = Arrays.asList(
            "PCSE00053", "PCSB00079", "PCSG00055", "PCSH00018", "PCSF00021"
    );

    private File getCustomPrefDir() {
        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(downloadsDir, CUSTOM_DATA_FOLDER_NAME);
    }

    private File getSetupStageDir() {
        File dir = new File(getCustomPrefDir(), "setup_stage");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void logCrash(Throwable t) {
        try {
            File dir = getCustomPrefDir();
            if (!dir.exists()) dir.mkdirs();
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            try (FileOutputStream fos = new FileOutputStream(new File(dir, "setup_crash.txt"), true)) {
                fos.write((sw.toString() + "\n---\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    private void prepareVitaDirectoriesAndConfig() {
        try {
            File customDir = getCustomPrefDir();
            new File(customDir, "ux0/app").mkdirs();
            new File(customDir, "vs0/sys/external").mkdirs();
            new File(customDir, "uma0").mkdirs();

            File configFile = new File(customDir, "config.yml");
            if (!configFile.exists()) {
                String targetPrefPath = customDir.getAbsolutePath() + "/";
                String yaml = "pref-path: \"" + targetPrefPath + "\"\n" +
                              "initial-setup: true\n" +
                              "backend-renderer: Vulkan\n";
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(yaml.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            logCrash(e);
        }
    }

    private File[] getAllPupFiles() {
        File[] staged = getSetupStageDir().listFiles((d, name) -> name.toUpperCase().endsWith(".PUP"));
        if (staged != null && staged.length > 0) return staged;

        File[] active = getCustomPrefDir().listFiles((d, name) -> name.toUpperCase().endsWith(".PUP"));
        return (active != null) ? active : new File[0];
    }

    private boolean hasBothFirmwareFilesReady() {
        if (new File(getCustomPrefDir(), "firmware_installed.flag").exists()) return true;
        File sysExternal = new File(getCustomPrefDir(), "vs0/sys/external");
        File[] installed = sysExternal.listFiles();
        if (installed != null && installed.length > 5) return true;

        return getAllPupFiles().length >= 2;
    }

    private String detectInstalledRaymanTitleId() {
        File appDir = new File(getCustomPrefDir(), "ux0/app");
        if (appDir.exists() && appDir.isDirectory()) {
            for (String id : ALLOWED_RAYMAN_IDS) {
                File gameFolder = new File(appDir, id);
                if (gameFolder.exists() && new File(gameFolder, "eboot.bin").exists()) {
                    return id;
                }
            }
        }
        return null;
    }

    private File getStagedGameFile() {
        File[] staged = getSetupStageDir().listFiles((d, name) -> {
            String low = name.toLowerCase();
            return low.endsWith(".zip") || low.endsWith(".vpk");
        });
        return (staged != null && staged.length > 0) ? staged[0] : null;
    }

    private void scheduleNextStepReturn(long delayMs) {
        try {
            Intent returnIntent = new Intent(this, SetupActivity.class);
            returnIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 777, returnIntent,
                    PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE
            );
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi);
            }
        } catch (Exception e) {
            logCrash(e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            logCrash(throwable);
            new Handler(Looper.getMainLooper()).post(() ->
                    Toast.makeText(getApplicationContext(), "Ошибка: " + throwable.getMessage(), Toast.LENGTH_LONG).show()
            );
        });
        super.onCreate(savedInstanceState);
        new Handler(Looper.getMainLooper()).postDelayed(this::checkStepAndProceed, 250);
    }

    private void checkStepAndProceed() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivityForResult(intent, STORAGE_PERM_CODE);
                } catch (Exception e) {
                    Intent fallback = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivityForResult(fallback, STORAGE_PERM_CODE);
                }
                return;
            }

            prepareVitaDirectoriesAndConfig();

            // 1. Если игра уже установлена в ux0/app — запускаем напрямую через -r
            String installedId = detectInstalledRaymanTitleId();
            if (installedId != null) {
                launchEmulatorWithArgs(new String[]{"-r", installedId});
                return;
            }

            // 2. Проверяем наличие обоих файлов прошивки
            if (!hasBothFirmwareFilesReady()) {
                showFirmwareDialog();
                return;
            }

            // 3. Проверяем наличие архива игры
            File stagedGame = getStagedGameFile();
            if (stagedGame == null) {
                showGameDialog();
                return;
            }

            // 4. Устанавливаем оба .PUP по очереди флагом --firmware
            File[] pups = getAllPupFiles();
            for (File pup : pups) {
                File doneMarker = new File(getCustomPrefDir(), "done_" + pup.getName() + ".flag");
                if (!doneMarker.exists()) {
                    doneMarker.createNewFile();
                    Toast.makeText(this, "Установка прошивки: " + pup.getName(), Toast.LENGTH_LONG).show();
                    scheduleNextStepReturn(7000);
                    launchEmulatorWithArgs(new String[]{"--firmware", pup.getAbsolutePath()});
                    return;
                }
            }

            new File(getCustomPrefDir(), "firmware_installed.flag").createNewFile();

            // 5. Распаковываем .zip/.vpk напрямую в ux0/app/<TITLE_ID>/ и запускаем через -r
            Toast.makeText(this, "Распаковка Rayman Origins...", Toast.LENGTH_LONG).show();
            new Thread(() -> {
                String extractedId = extractGameZipToUx0(stagedGame);
                runOnUiThread(() -> {
                    if (extractedId != null) {
                        launchEmulatorWithArgs(new String[]{"-r", extractedId});
                    } else {
                        showErrorDialog("Не удалось распаковать архив Rayman Origins в ux0/app!", this::showGameDialog);
                    }
                });
            }).start();
        } catch (Throwable e) {
            logCrash(e);
            Toast.makeText(this, "Ошибка: " + e.toString(), Toast.LENGTH_LONG).show();
        }
    }
    private void launchEmulatorWithArgs(String[] args) {
        Intent intent = new Intent(this, Emulator.class);
        intent.putExtra("AppStartParameters", args);
        startActivity(intent);
        finish();
    }

    private void showFirmwareDialog() {
        if (isFinishing() || isDestroyed()) return;
        File[] staged = getAllPupFiles();
        int count = staged.length;

        String msg = (count == 1)
                ? "Выбран только 1 файл прошивки (" + staged[0].getName() + "). Пожалуйста, укажите второй обязательный файл (PSVUPDAT.PUP и PSV2UPDAT.PUP)!"
                : "Здравствуйте! Укажите пожалуйста оба файла прошивки PS Vita: PSVUPDAT.PUP и PSV2UPDAT.PUP";

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Установите Прошивку (PSVUPDAT.PUP, PSV2UPDAT.PUP)")
                .setMessage(msg)
                .setCancelable(false)
                .setNegativeButton("Выход", (d, w) -> finishAffinity())
                .setPositiveButton("Выбрать файлы", (d, w) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    startActivityForResult(Intent.createChooser(intent, "Выберите PSVUPDAT.PUP и PSV2UPDAT.PUP"), PICK_FIRMWARE_CODE);
                })
                .show();
    }

    private void showGameDialog() {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Rayman Origins")
                .setMessage("укажите файл Rayman Origins в формате .zip (NoNpDRM) или .vpk, без этого файла и прошивки игра не запустится!")
                .setCancelable(false)
                .setNegativeButton("Выход", (d, w) -> finishAffinity())
                .setPositiveButton("Выбрать файл", (d, w) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    startActivityForResult(Intent.createChooser(intent, "Выберите Rayman Origins (.zip или .vpk)"), PICK_GAME_CODE);
                })
                .show();
    }

    private void showErrorDialog(String text, Runnable onRetry) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Ошибка")
                .setMessage(text)
                .setCancelable(false)
                .setNegativeButton("Выход", (d, w) -> finishAffinity())
                .setPositiveButton("Повторить", (d, w) -> onRetry.run())
                .show();
    }

    private boolean copyUriToStage(Uri uri, String targetName) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(new File(getSetupStageDir(), targetName))) {
            if (in == null) return false;
            byte[] buf = new byte[1024 * 1024];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            return true;
        } catch (Exception e) {
            logCrash(e);
            return false;
        }
    }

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
                        if (sfoContent.contains(allowedId)) return true;
                    }
                    return false;
                }
            }
        } catch (Exception e) {
            logCrash(e);
        }
        return false;
    }

    private String extractGameZipToUx0(File zipFile) {
        String detectedId = null;
        try (FileInputStream fis = new FileInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace("\\", "/");
                if (name.endsWith("sce_sys/param.sfo") || name.equals("param.sfo")) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = zis.read(buf)) != -1) baos.write(buf, 0, n);
                    String sfo = new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
                    for (String id : ALLOWED_RAYMAN_IDS) {
                        if (sfo.contains(id)) {
                            detectedId = id;
                            break;
                        }
                    }
                    break;
                }
            }
        } catch (Exception e) {
            logCrash(e);
        }

        if (detectedId == null) return null;

        File targetGameDir = new File(getCustomPrefDir(), "ux0/app/" + detectedId);
        targetGameDir.mkdirs();

        try (FileInputStream fis = new FileInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = zis.getNextEntry()) != null) {
                String entryName = entry.getName().replace("\\", "/");
                if (entryName.startsWith("/")) entryName = entryName.substring(1);
                if (entryName.isEmpty()) continue;

                int idPos = entryName.indexOf(detectedId + "/");
                String relPath = (idPos != -1)
                        ? entryName.substring(idPos + detectedId.length() + 1)
                        : entryName;

                if (relPath.isEmpty()) continue;

                File outFile = new File(targetGameDir, relPath);
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    if (outFile.getParentFile() != null) outFile.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        int len;
                        while ((len = zis.read(buffer)) != -1) {
                            fos.write(buffer, 0, len);
                        }
                    }
                }
            }
            return detectedId;
        } catch (Exception e) {
            logCrash(e);
            return null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == STORAGE_PERM_CODE) {
            checkStepAndProceed();
            return;
        }

        if (requestCode == PICK_FIRMWARE_CODE) {
            if (resultCode != RESULT_OK || data == null) {
                showFirmwareDialog();
                return;
            }
            ArrayList<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                ClipData clip = data.getClipData();
                for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }

            for (int i = 0; i < uris.size(); i++) {
                DocumentFile doc = DocumentFile.fromSingleUri(this, uris.get(i));
                String name = (doc != null && doc.getName() != null) ? doc.getName() : ("FW_" + i + ".PUP");
                if (!name.toUpperCase().endsWith(".PUP")) {
                    showErrorDialog("Неверный файл! Укажите оба файла прошивки: PSVUPDAT.PUP и PSV2UPDAT.PUP.", this::showFirmwareDialog);
                    return;
                }
                copyUriToStage(uris.get(i), name);
            }
            checkStepAndProceed();
            return;
        }

        if (requestCode == PICK_GAME_CODE) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                showGameDialog();
                return;
            }
            Uri uri = data.getData();
            DocumentFile doc = DocumentFile.fromSingleUri(this, uri);
            String name = (doc != null && doc.getName() != null) ? doc.getName().toLowerCase() : "";
            if (!name.endsWith(".zip") && !name.endsWith(".vpk")) {
                showErrorDialog("Укажите файл Rayman Origins в формате .zip (NoNpDRM) или .vpk!", this::showGameDialog);
                return;
            }
            if (!isValidRaymanArchive(uri)) {
                showErrorDialog("Блокировка: этот файл не является игрой Rayman Origins! Импорт других игр запрещён.", this::showGameDialog);
                return;
            }
            copyUriToStage(uri, name.endsWith(".vpk") ? "rayman_origins.vpk" : "rayman_origins.zip");
            checkStepAndProceed();
        }
    }
}
