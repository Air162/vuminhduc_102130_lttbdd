package vn.edu.example.camera;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.TorchState;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;
import vn.edu.example.camera.databinding.ActivityMainBinding;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements SensorEventListener {
    private static final String TAG = "Camera";
    private static final float SHAKE_THRESHOLD_G = 2.5f;
    private static final long SHAKE_GAP_MS = 1000L;
    private static final long LUMA_UPDATE_MS = 250L;

    private ActivityMainBinding binding;
    private ExecutorService cameraExecutor;
    private ProcessCameraProvider provider;
    private ImageCapture imageCapture;
    private ImageAnalysis analysis;
    private Camera camera;
    private boolean frontCamera;
    private boolean bindingCamera;
    private boolean capturing;
    private boolean foreground;
    private volatile boolean showReadouts;
    private boolean permissionPromptInProgress;
    private Uri lastPhotoUri;

    private SensorManager sensorManager;
    private Sensor accelerometer;
    private long lastShake;
    private long lastSensorUi;
    private long lastLumaUi;
    private volatile int cameraGeneration;

    private final ActivityResultLauncher<String> requestCamera =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                permissionPromptInProgress = false;
                if (granted) startCamera();
                else showPermissionDenied();
            });

    private final ActivityResultLauncher<String> requestStorage =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) showStatus("Đã cấp quyền lưu ảnh. Bấm Chụp ảnh để tiếp tục.");
                else {
                    showStatus("Chưa có quyền lưu ảnh.");
                    new AlertDialog.Builder(this)
                            .setMessage("Android 7–9 cần quyền bộ nhớ để lưu ảnh vào Pictures. Bạn có thể cấp trong Cài đặt.")
                            .setPositiveButton("Mở Cài đặt", (d, w) -> openSettings())
                            .setNegativeButton("Hủy", null).show();
                }
            });

    private final ActivityResultLauncher<Void> quickShot =
            registerForActivityResult(new ActivityResultContracts.TakePicturePreview(), bitmap -> {
                if (bitmap != null) {
                    binding.imgResult.setImageBitmap(bitmap);
                    binding.imgResult.setVisibility(View.VISIBLE);
                    showStatus("Đã nhận ảnh thu nhỏ từ camera hệ thống.");
                }
            });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        UiInsets.apply(getWindow(), binding.getRoot());
        binding.previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        cameraExecutor = Executors.newSingleThreadExecutor();

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        accelerometer = sensorManager == null ? null
                : sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accelerometer == null) {
            binding.switchShake.setChecked(false);
            binding.switchShake.setEnabled(false);
            binding.tvXyz.setText("Thiết bị không có gia tốc kế.");
        }

        if (state != null) {
            frontCamera = state.getBoolean("front");
            showReadouts = state.getBoolean("showReadouts");
            String savedUri = state.getString("lastPhoto");
            if (savedUri != null) {
                lastPhotoUri = Uri.parse(savedUri);
                binding.btnOpenPhoto.setEnabled(true);
            }
            lastShake = state.getLong("lastShake");
        }
        setReadoutsVisible(showReadouts);
        binding.btnToggleReadouts.setOnClickListener(v -> setReadoutsVisible(!showReadouts));
        binding.btnPermission.setOnClickListener(v -> checkAndStart());
        binding.btnCapture.setOnClickListener(v -> takePhoto(false));
        binding.btnSwitch.setOnClickListener(v -> switchCamera());
        binding.btnTorch.setOnClickListener(v -> toggleTorch());
        binding.btnSensor.setOnClickListener(v -> {
            if (!capturing) startActivity(new Intent(this, SensorActivity.class));
        });
        binding.btnQuick.setOnClickListener(v -> launchQuickShot());
        binding.btnOpenPhoto.setOnClickListener(v -> openLastPhoto());

        if (hasCameraPermission()) startCamera();
        else if (state == null && !getPreferences(MODE_PRIVATE).getBoolean("askedCamera", false)) {
            checkAndStart();
        } else showPermissionDenied();
    }

    private void setReadoutsVisible(boolean visible) {
        showReadouts = visible;
        int visibility = visible ? View.VISIBLE : View.GONE;
        binding.tvLuma.setVisibility(visibility);
        binding.tvXyz.setVisibility(visibility);
        binding.tvForce.setVisibility(visibility);
        binding.btnToggleReadouts.setText(visible
                ? "Ẩn thông số cảm biến" : "Hiện thông số cảm biến");
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void checkAndStart() {
        if (hasCameraPermission()) {
            startCamera();
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            new AlertDialog.Builder(this)
                    .setTitle("Cần quyền Camera")
                    .setMessage("Camera cần camera để xem trước, chụp và phân tích độ sáng ảnh.")
                    .setPositiveButton("Đồng ý", (d, w) -> askCamera())
                    .setNegativeButton("Hủy", (d, w) -> showPermissionDenied())
                    .show();
        } else if (getPreferences(MODE_PRIVATE).getBoolean("askedCamera", false)) {
            new AlertDialog.Builder(this)
                    .setTitle("Quyền Camera")
                    .setMessage("Nếu hệ thống không hiện hộp thoại xin quyền, hãy cấp quyền Camera trong Cài đặt.")
                    .setPositiveButton("Mở Cài đặt", (d, w) -> openSettings())
                    .setNeutralButton("Thử lại", (d, w) -> askCamera())
                    .setNegativeButton("Hủy", null).show();
        } else askCamera();
    }

    private void askCamera() {
        if (permissionPromptInProgress) return;
        permissionPromptInProgress = true;
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedCamera", true).apply();
        requestCamera.launch(Manifest.permission.CAMERA);
    }

    private void showPermissionDenied() {
        binding.btnPermission.setText("Cấp quyền camera");
        binding.btnPermission.setVisibility(View.VISIBLE);
        binding.btnCapture.setEnabled(false);
        binding.btnSwitch.setEnabled(false);
        binding.btnTorch.setEnabled(false);
        showStatus("Chưa có quyền Camera. Bạn vẫn có thể xem cảm biến.");
    }

    private void openSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    private void startCamera() {
        if (!hasCameraPermission() || isDestroyed() || bindingCamera || camera != null) return;
        bindingCamera = true;
        binding.btnPermission.setVisibility(View.GONE);
        showStatus("Đang mở camera…");
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            if (isDestroyed() || isFinishing()) return;
            bindingCamera = false;
            try {
                if (!hasCameraPermission()) {
                    showPermissionDenied();
                    return;
                }
                provider = future.get();
                bindCamera();
            } catch (Exception e) {
                Log.e(TAG, "Không mở được camera", e);
                showStatus("Không mở được camera. Kiểm tra thiết bị hoặc quyền.");
                binding.btnPermission.setText("Thử mở lại camera");
                binding.btnPermission.setVisibility(View.VISIBLE);
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCamera() {
        if (provider == null || !hasCameraPermission() || isDestroyed()) return;
        cameraGeneration++;
        camera = null;
        imageCapture = null;
        if (analysis != null) analysis.clearAnalyzer();
        analysis = null;
        binding.btnCapture.setEnabled(false);
        binding.btnSwitch.setEnabled(false);
        binding.btnTorch.setEnabled(false);
        binding.tvLuma.setText("Luma: — / 255");

        try {
            CameraSelector chosen = frontCamera ? CameraSelector.DEFAULT_FRONT_CAMERA
                    : CameraSelector.DEFAULT_BACK_CAMERA;
            CameraSelector alternate = frontCamera ? CameraSelector.DEFAULT_BACK_CAMERA
                    : CameraSelector.DEFAULT_FRONT_CAMERA;
            if (!provider.hasCamera(chosen)) {
                if (!provider.hasCamera(alternate)) {
                    showStatus("Thiết bị không có camera phù hợp.");
                    return;
                }
                frontCamera = !frontCamera;
                chosen = alternate;
            }
            int rotation = binding.previewView.getDisplay() == null ? Surface.ROTATION_0
                    : binding.previewView.getDisplay().getRotation();
            Preview preview = new Preview.Builder().setTargetRotation(rotation).build();
            preview.setSurfaceProvider(binding.previewView.getSurfaceProvider());

            ImageCapture capture = new ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(rotation).build();
            ImageAnalysis analyzer = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetRotation(rotation).build();
            int generation = cameraGeneration;
            analyzer.setAnalyzer(cameraExecutor, image -> analyzeLuma(image, generation));

            provider.unbindAll();
            try {
                camera = provider.bindToLifecycle(this, chosen, preview, capture, analyzer);
                analysis = analyzer;
            } catch (IllegalArgumentException comboNotSupported) {

                analyzer.clearAnalyzer();
                provider.unbindAll();
                camera = provider.bindToLifecycle(this, chosen, preview, capture);
                binding.tvLuma.setText("Luma: không hỗ trợ");
                Log.w(TAG, "Thiết bị không hỗ trợ cả Preview + Capture + Analysis", comboNotSupported);
            }
            imageCapture = capture;
            binding.btnCapture.setEnabled(true);
            CameraSelector other = frontCamera ? CameraSelector.DEFAULT_BACK_CAMERA
                    : CameraSelector.DEFAULT_FRONT_CAMERA;
            binding.btnSwitch.setEnabled(provider.hasCamera(other));
            binding.btnTorch.setEnabled(camera.getCameraInfo().hasFlashUnit());
            binding.btnTorch.setText("Đèn flash");
            showStatus(frontCamera ? "Camera trước · Sẵn sàng" : "Camera sau · Sẵn sàng");
        } catch (Exception e) {
            Log.e(TAG, "Lỗi bind camera", e);
            showStatus("Không thể sử dụng camera trên thiết bị này.");
            camera = null;
            imageCapture = null;
            binding.btnCapture.setEnabled(false);
            binding.btnPermission.setText("Thử mở lại camera");
            binding.btnPermission.setVisibility(View.VISIBLE);
        }
    }

    private void analyzeLuma(ImageProxy image, int generation) {
        try {
            long now = SystemClock.elapsedRealtime();
            if (!showReadouts || now - lastLumaUi < LUMA_UPDATE_MS || generation != cameraGeneration) return;
            lastLumaUi = now;
            ImageProxy.PlaneProxy plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int base = buffer.position();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            long sum = 0;
            int count = 0;

            for (int y = 0; y < image.getHeight(); y += 4) {
                for (int x = 0; x < image.getWidth(); x += 4) {
                    long index = (long) base + (long) y * rowStride + (long) x * pixelStride;
                    if (index >= buffer.limit()) continue;
                    sum += buffer.get((int) index) & 0xFF;
                    count++;
                }
            }
            if (count > 0) {
                String text = String.format(Locale.US, "Luma: %.0f / 255", (double) sum / count);
                runOnUiThread(() -> {
                    if (!isDestroyed() && foreground && showReadouts && generation == cameraGeneration)
                        binding.tvLuma.setText(text);
                });
            }
        } finally {
            image.close();
        }
    }

    private void switchCamera() {
        if (capturing || camera == null || provider == null) return;
        frontCamera = !frontCamera;
        bindCamera();
    }

    private void toggleTorch() {
        if (camera == null || !camera.getCameraInfo().hasFlashUnit()) return;
        Camera current = camera;
        Integer state = current.getCameraInfo().getTorchState().getValue();
        boolean enable = state == null || state != TorchState.ON;
        ListenableFuture<Void> result = current.getCameraControl().enableTorch(enable);
        result.addListener(() -> {
            if (isDestroyed() || camera != current) return;
            try {
                result.get();
                binding.btnTorch.setText(enable ? "Flash: bật" : "Đèn flash");
            } catch (Exception e) {
                showStatus("Không bật/tắt được đèn flash.");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private boolean hasStoragePermission() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                || ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void takePhoto(boolean fromShake) {
        if (imageCapture == null || !foreground || capturing || !hasCameraPermission()) return;
        if (!hasStoragePermission()) {
            if (!fromShake) requestStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return;
        }

        String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(new Date()) + ".jpg";
        ImageCapture.OutputFileOptions options;
        File legacyFile = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Camera");
                options = new ImageCapture.OutputFileOptions.Builder(getContentResolver(),
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build();
            } else {

                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "Camera");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Không tạo được thư mục.");
                legacyFile = new File(dir, name);
                options = new ImageCapture.OutputFileOptions.Builder(legacyFile).build();
            }
        } catch (Exception e) {
            Log.e(TAG, "Không tạo được nơi lưu ảnh", e);
            showStatus("Không chuẩn bị được nơi lưu ảnh.");
            return;
        }

        capturing = true;
        binding.btnCapture.setEnabled(false);
        binding.btnSwitch.setEnabled(false);
        binding.btnSensor.setEnabled(false);
        binding.btnQuick.setEnabled(false);
        showStatus("Đang chụp và lưu ảnh…");
        if (fromShake) vibrate();

        final File oldFile = legacyFile;
        try {
            imageCapture.takePicture(options, ContextCompat.getMainExecutor(this),
                    new ImageCapture.OnImageSavedCallback() {
                        @Override
                        public void onImageSaved(@NonNull ImageCapture.OutputFileResults results) {
                            if (oldFile != null) {
                                MediaScannerConnection.scanFile(getApplicationContext(),
                                        new String[]{oldFile.getAbsolutePath()}, new String[]{"image/jpeg"},
                                        (path, uri) -> runOnUiThread(() -> finishCapture(name, uri)));
                            } else finishCapture(name, results.getSavedUri());
                        }

                        @Override
                        public void onError(@NonNull ImageCaptureException e) {
                            if (oldFile != null && oldFile.exists()) oldFile.delete();
                            Log.e(TAG, "Lỗi chụp ảnh", e);
                            finishCapture(null, null);
                        }
                    });
        } catch (RuntimeException e) {
            Log.e(TAG, "Không gửi được yêu cầu chụp", e);
            if (oldFile != null && oldFile.exists()) oldFile.delete();
            finishCapture(null, null);
        }
    }

    private void finishCapture(String name, Uri uri) {
        if (isDestroyed() || isFinishing()) return;
        capturing = false;
        binding.btnCapture.setEnabled(imageCapture != null && hasCameraPermission());
        binding.btnSensor.setEnabled(true);
        binding.btnQuick.setEnabled(true);
        if (provider != null) {
            try {
                binding.btnSwitch.setEnabled(provider.hasCamera(frontCamera
                        ? CameraSelector.DEFAULT_BACK_CAMERA : CameraSelector.DEFAULT_FRONT_CAMERA));
            } catch (Exception e) {
                binding.btnSwitch.setEnabled(false);
            }
        }
        if (name != null) {
            lastPhotoUri = uri;
            binding.btnOpenPhoto.setEnabled(uri != null);
            showStatus("Đã lưu Pictures/Camera/" + name);
            Toast.makeText(this, "Đã lưu ảnh", Toast.LENGTH_SHORT).show();
            Log.i(TAG, "Đã lưu ảnh: " + uri);
        } else showStatus("Chụp ảnh thất bại. Hãy thử lại.");
    }

    private void launchQuickShot() {
        if (capturing) return;
        if (!hasCameraPermission()) {
            checkAndStart();
            return;
        }
        try {
            quickShot.launch(null);
        } catch (ActivityNotFoundException | SecurityException e) {
            showStatus("Không tìm thấy camera hệ thống hoặc chưa có quyền.");
        }
    }

    private void openLastPhoto() {
        if (lastPhotoUri == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(lastPhotoUri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            showStatus("Mở ảnh trong ứng dụng Thư viện.");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        if (accelerometer != null) {
            sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);
        }
        if (hasCameraPermission()) startCamera();
        else if (!permissionPromptInProgress) showPermissionDenied();
    }

    @Override
    protected void onPause() {
        foreground = false;
        if (sensorManager != null) sensorManager.unregisterListener(this);
        super.onPause();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER || !foreground) return;
        float x = event.values[0], y = event.values[1], z = event.values[2];
        double force = Math.sqrt(x*x + y*y + z*z) / SensorManager.GRAVITY_EARTH;
        long now = SystemClock.elapsedRealtime();
        if (showReadouts && now - lastSensorUi >= 100) {
            lastSensorUi = now;
            binding.tvXyz.setText(String.format(Locale.US, "x: %.1f   y: %.1f   z: %.1f", x, y, z));
            binding.tvForce.setText(String.format(Locale.US, "Gia tốc: %.2f g | Ngưỡng 2,5 g", force));
        }
        if (force > SHAKE_THRESHOLD_G && now - lastShake >= SHAKE_GAP_MS
                && binding.switchShake.isChecked() && !capturing && imageCapture != null
                && hasCameraPermission() && hasStoragePermission()) {
            lastShake = now;
            takePhoto(true);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {

    }

    private void vibrate() {
        Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE));
        } else vibrator.vibrate(80);
    }

    private void showStatus(String text) {
        binding.tvStatus.setText(text);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        outState.putBoolean("front", frontCamera);
        outState.putBoolean("showReadouts", showReadouts);
        outState.putLong("lastShake", lastShake);
        if (lastPhotoUri != null) outState.putString("lastPhoto", lastPhotoUri.toString());
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        cameraGeneration++;
        if (sensorManager != null) sensorManager.unregisterListener(this);
        if (analysis != null) analysis.clearAnalyzer();
        if (cameraExecutor != null) cameraExecutor.shutdown();

        super.onDestroy();
    }
}
