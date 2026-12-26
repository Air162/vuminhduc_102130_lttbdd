package vn.edu.example.camera;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;

import java.util.List;
import java.util.Locale;
import vn.edu.example.camera.databinding.ActivitySensorBinding;

public class SensorActivity extends AppCompatActivity implements SensorEventListener {
    private ActivitySensorBinding binding;
    private SensorManager manager;
    private Sensor accel, light;
    private final float[] gravity = new float[3];
    private final float[] linear = new float[3];
    private static final float ALPHA = 0.8f;
    private boolean gravityInitialized;
    private long lastUi;
    private boolean showReadouts = true;
    private boolean showList;
    private boolean listLoaded;
    private boolean resumed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        binding = ActivitySensorBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        UiInsets.apply(getWindow(), binding.getRoot());
        binding.btnBack.setOnClickListener(v -> finish());

        manager = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (manager != null) {
            accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            light = manager.getDefaultSensor(Sensor.TYPE_LIGHT);
        }
        if (accel == null) binding.tvXyz.setText("Không có gia tốc kế.");
        if (light == null) binding.tvLight.setText("Không có TYPE_LIGHT.");
        if (state != null) {
            showReadouts = state.getBoolean("showReadouts", true);
            showList = state.getBoolean("showList");
        }
        setReadoutsVisible(showReadouts);
        setListVisible(showList);
        binding.btnToggleReadouts.setOnClickListener(v -> setReadoutsVisible(!showReadouts));
        binding.btnToggleList.setOnClickListener(v -> setListVisible(!showList));
    }

    private void setReadoutsVisible(boolean visible) {
        showReadouts = visible;
        binding.panelReadouts.setVisibility(visible ? View.VISIBLE : View.GONE);
        binding.btnToggleReadouts.setText(visible
                ? "Ẩn thông số cảm biến" : "Hiện thông số cảm biến");
        updateSensorListeners();
    }

    private void setListVisible(boolean visible) {
        showList = visible;
        if (visible && !listLoaded) {
            if (manager != null) listSensors();
            else binding.tvSensors.setText("Không truy cập được SensorManager.");
            listLoaded = true;
        }
        int visibility = visible ? View.VISIBLE : View.GONE;
        binding.tvCount.setVisibility(visibility);
        binding.tvSensors.setVisibility(visibility);
        binding.btnToggleList.setText(visible
                ? "Ẩn danh sách cảm biến" : "Hiện danh sách cảm biến");
    }

    private void listSensors() {
        List<Sensor> sensors = manager.getSensorList(Sensor.TYPE_ALL);
        binding.tvCount.setText("Danh sách cảm biến (" + sensors.size() + ")");
        StringBuilder text = new StringBuilder();
        for (Sensor s : sensors) {
            text.append(s.getName()).append('\n')
                    .append(s.getStringType()).append(" · ").append(s.getVendor())
                    .append(" · max ").append(s.getMaximumRange()).append("\n\n");
        }
        binding.tvSensors.setText(text.toString());
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        updateSensorListeners();
    }

    private void updateSensorListeners() {
        if (manager == null) return;
        manager.unregisterListener(this);
        if (!resumed || !showReadouts) return;
        gravityInitialized = false;
        if (accel != null) manager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI);
        if (light != null) manager.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (manager != null) manager.unregisterListener(this);
        super.onPause();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!showReadouts || !resumed) return;
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_LIGHT) {
            binding.tvLight.setText(String.format(Locale.US, "%.1f lx", event.values[0]));
            return;
        }
        if (type != Sensor.TYPE_ACCELEROMETER) return;

        for (int i = 0; i < 3; i++) {
            gravity[i] = gravityInitialized
                    ? ALPHA * gravity[i] + (1 - ALPHA) * event.values[i]
                    : event.values[i];
            linear[i] = event.values[i] - gravity[i];
        }
        gravityInitialized = true;

        long now = SystemClock.elapsedRealtime();
        if (now - lastUi < 100L) return;
        lastUi = now;
        binding.tvXyz.setText(String.format(Locale.US, "x: %.2f   y: %.2f   z: %.2f",
                event.values[0], event.values[1], event.values[2]));
        binding.tvLinear.setText(String.format(Locale.US, "Gia tốc tuyến tính: (%.2f, %.2f, %.2f) m/s²",
                linear[0], linear[1], linear[2]));
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putBoolean("showReadouts", showReadouts);
        outState.putBoolean("showList", showList);
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {

    }
}
