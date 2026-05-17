package com.example.app_data_collect;

import android.Manifest;
import android.content.pm.PackageManager;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.ar.core.Anchor;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.Config;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.UnavailableApkTooOldException;
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException;
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException;
import com.google.ar.core.exceptions.UnavailableSdkTooOldException;
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class MainActivity extends AppCompatActivity implements GLSurfaceView.Renderer {
    private static final int CAMERA_PERMISSION_REQUEST = 1001;
    private static final long SEND_INTERVAL_MS = 33L;

    private GLSurfaceView surfaceView;
    private EditText hostEdit;
    private EditText portEdit;
    private Button streamButton;
    private Button resetOriginButton;
    private TextView statusText;

    private Session arSession;
    private Anchor originAnchor;
    private boolean installRequested;
    private boolean surfaceReady;
    private volatile boolean resetOriginRequested = true;
    private int cameraTextureId = -1;
    private int viewportWidth;
    private int viewportHeight;
    private long lastSendTimeMs;

    private UdpPoseSender poseSender;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        surfaceView = findViewById(R.id.surface_view);
        hostEdit = findViewById(R.id.host_edit);
        portEdit = findViewById(R.id.port_edit);
        streamButton = findViewById(R.id.stream_button);
        resetOriginButton = findViewById(R.id.reset_origin_button);
        statusText = findViewById(R.id.status_text);

        surfaceView.setPreserveEGLContextOnPause(true);
        surfaceView.setEGLContextClientVersion(2);
        surfaceView.setRenderer(this);
        surfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);

        streamButton.setOnClickListener(v -> toggleStreaming());
        resetOriginButton.setOnClickListener(v -> {
            resetOriginRequested = true;
            setStatus("Origin reset requested");
        });
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(
                    this,
                    new String[]{Manifest.permission.CAMERA},
                    CAMERA_PERMISSION_REQUEST
            );
            return;
        }

        try {
            ensureSession();
            arSession.resume();
            surfaceView.onResume();
            setStatus("ARCore started, waiting for tracking");
        } catch (Exception e) {
            setStatus("Failed to start ARCore: " + e.getMessage());
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        surfaceView.onPause();
        stopStreaming();
        detachOriginAnchor();
        resetOriginRequested = true;
        if (arSession != null) {
            arSession.pause();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopStreaming();
        detachOriginAnchor();
        if (arSession != null) {
            arSession.close();
            arSession = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                onResume();
            } else {
                setStatus("Camera permission is required for ARCore");
            }
        }
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        cameraTextureId = createCameraTexture();
        surfaceReady = true;
        GLES20.glClearColor(0.02f, 0.03f, 0.05f, 1.0f);
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        viewportWidth = width;
        viewportHeight = height;
        GLES20.glViewport(0, 0, width, height);
        if (arSession != null) {
            arSession.setDisplayGeometry(getWindowManager().getDefaultDisplay().getRotation(), width, height);
        }
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

        if (arSession == null || !surfaceReady || cameraTextureId == -1) {
            return;
        }

        try {
            arSession.setCameraTextureName(cameraTextureId);
            if (viewportWidth > 0 && viewportHeight > 0) {
                arSession.setDisplayGeometry(
                        getWindowManager().getDefaultDisplay().getRotation(),
                        viewportWidth,
                        viewportHeight
                );
            }

            Frame frame = arSession.update();
            Camera camera = frame.getCamera();
            TrackingState trackingState = camera.getTrackingState();
            if (trackingState != TrackingState.TRACKING) {
                runOnUiThread(() -> setStatus("ARCore tracking state: " + trackingState));
                return;
            }

            Pose cameraPose = camera.getPose();
            ensureOriginAnchor(cameraPose);
            Pose relativePose = originAnchor.getPose().inverse().compose(cameraPose);
            maybeSendPose(frame.getTimestamp(), relativePose);
        } catch (CameraNotAvailableException e) {
            runOnUiThread(() -> setStatus("Camera is not available. Restart the app."));
        } catch (RuntimeException e) {
            runOnUiThread(() -> setStatus("AR frame update failed: " + e.getMessage()));
        }
    }

    private void ensureSession()
            throws UnavailableArcoreNotInstalledException,
            UnavailableUserDeclinedInstallationException,
            UnavailableApkTooOldException,
            UnavailableSdkTooOldException,
            UnavailableDeviceNotCompatibleException {
        if (arSession != null) {
            return;
        }

        ArCoreApk.InstallStatus installStatus = ArCoreApk.getInstance().requestInstall(this, !installRequested);
        installRequested = true;
        if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            return;
        }

        arSession = new Session(this);
        Config config = new Config(arSession);
        config.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE);
        arSession.configure(config);
    }

    private void ensureOriginAnchor(Pose cameraPose) {
        if (originAnchor != null && !resetOriginRequested) {
            return;
        }

        detachOriginAnchor();
        originAnchor = arSession.createAnchor(cameraPose);
        resetOriginRequested = false;
        runOnUiThread(() -> setStatus("Origin anchor set"));
    }

    private void detachOriginAnchor() {
        if (originAnchor != null) {
            originAnchor.detach();
            originAnchor = null;
        }
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void toggleStreaming() {
        if (poseSender != null && poseSender.isRunning()) {
            stopStreaming();
            return;
        }

        String host = hostEdit.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(portEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Invalid port", Toast.LENGTH_SHORT).show();
            return;
        }

        poseSender = new UdpPoseSender(host, port);
        poseSender.start();
        streamButton.setText("Stop UDP");
        setStatus("UDP target: " + host + ":" + port);
    }

    private void stopStreaming() {
        if (poseSender != null) {
            poseSender.stop();
            poseSender = null;
        }
        if (streamButton != null) {
            streamButton.setText("Start UDP");
        }
    }

    private void maybeSendPose(long frameTimestampNs, Pose pose) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastSendTimeMs < SEND_INTERVAL_MS) {
            return;
        }
        lastSendTimeMs = now;

        float[] t = pose.getTranslation();
        float[] q = pose.getRotationQuaternion();
        String payload = String.format(
                Locale.US,
                "{\"timestamp_ns\":%d,\"frame\":\"origin_anchor\",\"position_m\":[%.6f,%.6f,%.6f],\"quaternion_xyzw\":[%.6f,%.6f,%.6f,%.6f]}",
                frameTimestampNs,
                t[0],
                t[1],
                t[2],
                q[0],
                q[1],
                q[2],
                q[3]
        );

        UdpPoseSender sender = poseSender;
        if (sender != null && sender.isRunning()) {
            sender.send(payload);
        }

        runOnUiThread(() -> setStatus(String.format(
                Locale.US,
                "TRACKING origin-relative | x %.3f y %.3f z %.3f | UDP %s",
                t[0],
                t[1],
                t[2],
                sender != null && sender.isRunning() ? "on" : "off"
        )));
    }

    private void setStatus(String message) {
        statusText.setText(message);
    }

    private static int createCameraTexture() {
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        int textureId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        return textureId;
    }

    private static class UdpPoseSender {
        private final String host;
        private final int port;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private volatile boolean running;
        private DatagramSocket socket;
        private InetAddress address;

        UdpPoseSender(String host, int port) {
            this.host = host;
            this.port = port;
        }

        void start() {
            running = true;
            executor.execute(() -> {
                try {
                    address = InetAddress.getByName(host);
                    socket = new DatagramSocket();
                } catch (IOException e) {
                    running = false;
                }
            });
        }

        void send(String payload) {
            if (!running) {
                return;
            }
            executor.execute(() -> {
                DatagramSocket currentSocket = socket;
                InetAddress currentAddress = address;
                if (currentSocket == null || currentAddress == null) {
                    return;
                }
                byte[] data = payload.getBytes(StandardCharsets.UTF_8);
                DatagramPacket packet = new DatagramPacket(data, data.length, currentAddress, port);
                try {
                    currentSocket.send(packet);
                } catch (IOException e) {
                    running = false;
                }
            });
        }

        void stop() {
            running = false;
            if (socket != null) {
                socket.close();
                socket = null;
            }
            executor.shutdownNow();
        }

        boolean isRunning() {
            return running;
        }
    }
}
