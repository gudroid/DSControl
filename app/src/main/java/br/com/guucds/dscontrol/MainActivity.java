package br.com.guucds.dscontrol;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;

import org.json.JSONObject;

import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

/**
 * DS Control: interface web (assets/index.html) + Bluetooth nativo.
 * O canal 0xDEAF do DS Player não tem descritor de aviso (CCCD), por isso o Chrome
 * não recebe as respostas. Aqui o Android liga os avisos direto e repassa para a página.
 *
 * v5.0: tudo do Bluetooth roda na linha principal (sem disputa entre threads), a fila de
 * escrita não solta o pacote errado, reconexão com espera crescente, pede para ligar o
 * Bluetooth, conecta sozinho depois que a permissão é dada, salvar/abrir backup e copiar texto.
 */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {
    static final UUID SVC = UUID.fromString("0000deaf-0000-1000-8000-00805f9b34fb");
    static final UUID CHR = UUID.fromString("0000deaf-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int REQ_PERM = 1, REQ_FILE = 77, REQ_SAVE = 78, REQ_BT_ON = 79;

    WebView web;
    final Handler ui = new Handler(Looper.getMainLooper());
    BluetoothAdapter adapter;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic chr;
    final LinkedList<byte[]> queue = new LinkedList<>();
    boolean writing = false;
    boolean noRespInFlight = false;
    int seq = 0;              // número do pacote que está sendo enviado
    int retries = 0;          // tentativas seguidas do mesmo pacote
    boolean userClosed = false;
    boolean servicesAsked = false;
    Runnable afterPerm;            // o que fazer quando a permissão for liberada
    int reconnectTries = 0;
    BluetoothDevice lastDevice;
    ValueCallback<Uri[]> fileCb;
    String pendingSave;
    AlertDialog scanDlg;

    static final String LIC_PUB = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEMB5OzilAyrJhPDuE4jAFJFglV2mTC5JZwZEkbBh7Y45ZUJQ4hL5ne4uF/pxgXsw4cRpsKopP5QtHQaZ1fI8pFA==";
    static byte[] hexToBytes(String h){byte[] o=new byte[h.length()/2];for(int i=0;i<o.length;i++)o[i]=(byte)Integer.parseInt(h.substring(i*2,i*2+2),16);return o;}
    static byte[] toDer(byte[] raw){BigInteger r=new BigInteger(1,Arrays.copyOfRange(raw,0,32)),s=new BigInteger(1,Arrays.copyOfRange(raw,32,64));byte[] rb=r.toByteArray(),sb=s.toByteArray();byte[] o=new byte[6+rb.length+sb.length];o[0]=0x30;o[1]=(byte)(4+rb.length+sb.length);o[2]=2;o[3]=(byte)rb.length;System.arraycopy(rb,0,o,4,rb.length);o[4+rb.length]=2;o[5+rb.length]=(byte)sb.length;System.arraycopy(sb,0,o,6+rb.length,sb.length);return o;}

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // tela não apaga no carro
        // links (WhatsApp, Instagram, atualização) abrem fora do app
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return openOutside(url); }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return openOutside(r.getUrl().toString()); }
        });
        web.setWebChromeClient(new WebChromeClient() {
            // escolher capa na galeria ou arquivo de backup
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                boolean image = false;
                String[] at = p != null ? p.getAcceptTypes() : null;
                if (at != null) for (String t : at) if (t != null && t.startsWith("image")) image = true;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(image ? "image/*" : "*/*");
                try { startActivityForResult(Intent.createChooser(i, image ? "Escolher capa" : "Escolher arquivo"), REQ_FILE); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        web.setBackgroundColor(0xFF0B0B0F);
        web.addJavascriptInterface(new Bridge(), "AndroidBLE");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        askPermissions();
    }

    boolean openOutside(String url) {
        if (url == null || url.startsWith("file:") || url.startsWith("about:") || url.startsWith("javascript:")) return false;
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
        return true;
    }

    // ---------- permissões ----------
    String[] neededPerms() {
        if (Build.VERSION.SDK_INT >= 31)
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }
    boolean hasPerms() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : neededPerms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }
    void askPermissions() {
        if (Build.VERSION.SDK_INT >= 23 && !hasPerms()) requestPermissions(neededPerms(), REQ_PERM);
    }
    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_PERM) return;
        Runnable r = afterPerm; afterPerm = null;
        if (hasPerms()) { if (r != null) ui.postDelayed(r, 300); }   // permitiu: continua sozinho
        else if (r != null)
            js("onError", "Sem a permissão de Bluetooth o app não acha o DS Player. Libere em Ajustes do Android > Apps > DS Control > Permissões.");
    }
    boolean locationOn() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
                return lm == null || lm.isLocationEnabled();
            }
            return Settings.Secure.getInt(getContentResolver(), Settings.Secure.LOCATION_MODE, 3) != Settings.Secure.LOCATION_MODE_OFF;
        } catch (Exception e) { return true; }
    }

    // ---------- ponte com a página ----------
    void js(final String fn, final String arg) {
        // JSONObject.quote escapa aspas, barras e quebras de linha (antes uma quebra de linha travava a mensagem)
        final String a = JSONObject.quote(arg == null ? "" : arg);
        ui.post(() -> { if (web != null) web.evaluateJavascript("window.__ble&&window.__ble." + fn + "&&window.__ble." + fn + "(" + a + ")", null); });
    }
    void log(String m) { js("onLog", m); }

    class Bridge {
        @JavascriptInterface public boolean available() { return true; }
        // confere a assinatura da chave de licença (apenas verificação, com a chave pública embutida)
        @JavascriptInterface public boolean licenseVerify(String payloadHex, String sigHex) {
            try {
                byte[] pay = hexToBytes(payloadHex), raw = hexToBytes(sigHex);
                if (raw.length != 64) return false;
                byte[] der = toDer(raw);
                PublicKey pk = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.decode(LIC_PUB, Base64.DEFAULT)));
                Signature v = Signature.getInstance("SHA256withECDSA");
                v.initVerify(pk); v.update(pay); return v.verify(der);
            } catch (Exception e) { return false; }
        }
        @JavascriptInterface public void fullscreen(final boolean on){
            ui.post(()->{ View d=getWindow().getDecorView();
              if(on) d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
              else d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE); });
        }
        @JavascriptInterface public String deviceId() {
            try { String a = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
                  return a != null ? a : Build.FINGERPRINT; } catch (Exception e) { return ""; }
        }
        @JavascriptInterface public void connect() { ui.post(MainActivity.this::startScan); }
        @JavascriptInterface public void autoConnect() { ui.post(MainActivity.this::doAutoConnect); }
        @JavascriptInterface public void openUrl(final String u){ ui.post(() -> openOutside(u)); }
        @JavascriptInterface public void copy(final String text) {
            ui.post(() -> { try { ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DS Control", text)); } catch (Exception ignored) {} });
        }
        // salva o backup num arquivo que a pessoa escolhe (Downloads, Drive…)
        @JavascriptInterface public void saveText(final String name, final String text) {
            ui.post(() -> {
                pendingSave = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_SAVE); } catch (Exception e) { pendingSave = null; js("onSaved", "erro"); }
            });
        }
        @JavascriptInterface public void disconnect() {
            ui.post(() -> {
                userClosed = true; ui.removeCallbacks(reconnectRun);
                if (gatt != null) { try { gatt.disconnect(); } catch (Exception ignored) {} gatt.close(); gatt = null; }
                chr = null; writing = false; synchronized (queue) { queue.clear(); }
                js("onDisconnected", "");
            });
        }
        @JavascriptInterface public void write(String hex) {
            byte[] data;
            try { data = fromHex(hex); } catch (Exception e) { return; }
            if (data.length == 0) return;
            synchronized (queue) { if (queue.size() < 300) queue.add(data); }
            ui.post(MainActivity.this::pump);
        }
    }

    // ---------- busca de aparelhos ----------
    void startScan() {
        if (adapter == null) { js("onError", "Este celular não tem Bluetooth"); return; }
        if (!hasPerms()) { afterPerm = this::startScan; askPermissions(); js("onError", "Permita o acesso ao Bluetooth (Dispositivos por perto)"); return; }
        if (!adapter.isEnabled()) {
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON); }
            catch (Exception e) { js("onError", "Ligue o Bluetooth do celular"); }
            return;
        }
        if (scanDlg != null && scanDlg.isShowing()) return;   // já está procurando
        final BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
        if (sc == null) { js("onError", "O Bluetooth ainda está ligando. Tente de novo."); return; }
        final boolean noLocation = Build.VERSION.SDK_INT < 31 && !locationOn();
        final List<BluetoothDevice> found = new ArrayList<>();
        final ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        final ScanCallback scb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                final BluetoothDevice d = r.getDevice();
                ScanRecord rec = r.getScanRecord();
                String n = (rec != null && rec.getDeviceName() != null) ? rec.getDeviceName() : d.getName();
                final boolean byName = n != null && (n.startsWith("DSPlayer") || n.startsWith("DS Player"));
                boolean bySvc = false;
                if (rec != null && rec.getServiceUuids() != null) {
                    for (android.os.ParcelUuid pu : rec.getServiceUuids()) if (pu.getUuid().equals(SVC)) { bySvc = true; break; }
                }
                if (!byName && !bySvc) return;
                final String nn = n;
                ui.post(() -> {   // lista e nomes mudam juntos, sempre na linha principal
                    for (BluetoothDevice x : found) if (x.getAddress().equals(d.getAddress())) return;
                    found.add(d);
                    String addr = d.getAddress();
                    names.add((nn != null ? nn : "DS Player") + (byName ? "" : " [" + (addr.length() >= 5 ? addr.substring(addr.length() - 5) : addr) + "]"));
                });
            }
            @Override public void onScanFailed(int code) { log("busca falhou (código " + code + ")"); }
        };
        final Runnable stop = () -> { try { sc.stopScan(scb); } catch (Exception ignored) {} };
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Procurando DS Player…")
                .setAdapter(names, (di, which) -> { stop.run(); if (which >= 0 && which < found.size()) { reconnectTries = 0; connectTo(found.get(which)); } })
                .setNegativeButton("Cancelar", (di, w) -> stop.run())
                .create();
        dlg.setOnDismissListener(di -> stop.run());
        scanDlg = dlg;
        dlg.show();
        // inclui aparelhos já pareados/conectados (que não aparecem na busca por já estarem em uso)
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                String n = d.getName();
                if (n != null && (n.startsWith("DSPlayer") || n.startsWith("DS Player"))) {
                    boolean dup = false;
                    for (BluetoothDevice x : found) if (x.getAddress().equals(d.getAddress())) dup = true;
                    if (!dup) { found.add(d); names.add(n + " (pareado)"); }
                }
            }
        } catch (Exception ignored) {}
        try {
            ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            sc.startScan(null, st, scb);
        } catch (Exception e) { log("não deu para procurar: " + e.getMessage()); }
        ui.postDelayed(() -> {
            stop.run();
            if (dlg.isShowing()) dlg.setTitle(!found.isEmpty() ? "Toque no seu DS Player"
                    : noLocation ? "Nada encontrado. Ligue a Localização do celular e tente de novo"
                    : "Nenhum DS Player encontrado");
        }, 10000);
    }

    // ---------- conexão ----------
    void doAutoConnect() {
        // a permissão ainda está sendo pedida (janela aberta ao abrir o app): conecta quando liberar
        if (!hasPerms()) { afterPerm = this::doAutoConnect; return; }
        try {
            String a = getSharedPreferences("dsc", 0).getString("lastAddr", null);
            if (a != null && adapter != null && adapter.isEnabled()) { reconnectTries = 0; connectTo(adapter.getRemoteDevice(a)); }
            else startScan();
        } catch (Exception e) { startScan(); }
    }
    final Runnable reconnectRun = () -> {
        if (gatt == null && !userClosed && lastDevice != null) { log("reconectando… (tentativa " + reconnectTries + ")"); connectTo(lastDevice); }
    };
    void scheduleReconnect() {
        if (userClosed || lastDevice == null) return;
        reconnectTries++;
        long wait = Math.min(30000L, 2000L * reconnectTries);   // 2 s, 4 s, 6 s… até 30 s
        ui.removeCallbacks(reconnectRun);
        ui.postDelayed(reconnectRun, wait);
        js("onReconnecting", String.valueOf(wait / 1000));
    }
    void connectTo(BluetoothDevice d) {
        ui.removeCallbacks(reconnectRun);
        lastDevice = d; userClosed = false; servicesAsked = false;
        try{ getSharedPreferences("dsc",0).edit().putString("lastAddr", d.getAddress()).apply(); }catch(Exception e){}
        if (gatt != null) { try { gatt.disconnect(); } catch (Exception ignored) {} gatt.close(); gatt = null; }
        chr = null; writing = false; synchronized (queue) { queue.clear(); }
        log("conectando em " + d.getName());
        try {
            if (Build.VERSION.SDK_INT >= 23) gatt = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            else gatt = d.connectGatt(this, false, cb);
        } catch (Exception e) { gatt = null; log("erro ao conectar: " + e.getMessage()); }
        if (gatt == null) scheduleReconnect();
    }
    void discover(BluetoothGatt g) {
        if (servicesAsked || g != gatt) return;
        servicesAsked = true;
        if (!g.discoverServices()) { log("não deu para ler os serviços"); g.disconnect(); }
    }

    // os avisos do Bluetooth chegam em outra thread: tudo é repassado para a linha principal
    final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, final int status, final int state) {
            ui.post(() -> onState(g, status, state));
        }
        @Override public void onMtuChanged(final BluetoothGatt g, final int mtu, int status) {
            ui.post(() -> { log("MTU " + mtu); discover(g); });
        }
        @Override public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            ui.post(() -> onServices(g, status));
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            js("onData", toHex(c.getValue()));
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            js("onData", toHex(v));
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, final int status) {
            ui.post(() -> {
                if (status != 0) log("escrita status " + status);
                if (noRespInFlight) return;            // esse tipo é liberado pelo tempo
                final int id = seq;
                ui.postDelayed(() -> release(id), 30);
            });
        }
    };

    void onState(BluetoothGatt g, int status, int state) {
        if (g != gatt) { try { g.close(); } catch (Exception ignored) {} return; }   // conexão antiga
        if (state == BluetoothProfile.STATE_CONNECTED) {
            log("conectado (status " + status + ")");
            reconnectTries = 0; servicesAsked = false;
            ui.postDelayed(() -> {
                if (g != gatt) return;
                boolean asked = false;
                try { asked = g.requestMtu(64); } catch (Exception ignored) {}
                if (!asked) discover(g);
                else ui.postDelayed(() -> discover(g), 1500);   // alguns aparelhos nunca respondem o MTU
            }, 300);
        } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
            log("desconectou (status " + status + ")");
            chr = null; writing = false; synchronized (queue) { queue.clear(); }
            g.close(); gatt = null;
            js("onDisconnected", "");
            scheduleReconnect();
        }
    }

    void onServices(BluetoothGatt g, int status) {
        if (g != gatt) return;
        if (status != BluetoothGatt.GATT_SUCCESS) { log("serviços: status " + status); g.disconnect(); return; }
        BluetoothGattService s = g.getService(SVC);
        if (s == null) { js("onError", "Serviço DEAF não encontrado"); g.disconnect(); return; }
        BluetoothGattCharacteristic c = s.getCharacteristic(CHR);
        if (c == null) { js("onError", "Canal DEAF não encontrado"); g.disconnect(); return; }
        chr = c;
        boolean ok = g.setCharacteristicNotification(c, true);
        log("avisos ligados no Android: " + ok);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d != null) {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            else { d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); g.writeDescriptor(d); }
            log("descritor de aviso gravado");
        } else log("aparelho sem descritor (normal neste modelo)");
        final String name = g.getDevice().getName();
        ui.postDelayed(() -> { if (g == gatt) { js("onConnected", name); pump(); } }, 300);
    }

    // ---------- fila de escrita: um pacote por vez ----------
    void pump() {
        if (writing || gatt == null || chr == null) return;
        byte[] next;
        synchronized (queue) { next = queue.poll(); }
        if (next == null) return;
        writing = true;
        final int id = ++seq;
        int type = (chr.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ok = gatt.writeCharacteristic(chr, next, type) == BluetoothStatusCodes.SUCCESS;
            } else {
                chr.setWriteType(type);
                chr.setValue(next);
                ok = gatt.writeCharacteristic(chr);
            }
        } catch (Exception e) { ok = false; }
        if (!ok) {   // Bluetooth ocupado: tenta o mesmo pacote de novo daqui a pouco
            writing = false;
            if (++retries > 40) { retries = 0; log("pacote descartado depois de várias tentativas"); }
            else synchronized (queue) { queue.addFirst(next); }
            ui.postDelayed(this::pump, 60);
            return;
        }
        retries = 0;
        noRespInFlight = type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        if (noRespInFlight) ui.postDelayed(() -> release(id), 40);
        // trava de segurança: se o aparelho não confirmar, libera ESTE pacote (e não outro)
        ui.postDelayed(() -> release(id), 800);
    }
    void release(int id) {
        if (writing && seq == id) { writing = false; pump(); }
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("window.__ble&&window.__ble.onBack&&window.__ble.onBack()", r -> {
            if (!"true".equals(r)) superBack();
        });
    }
    void superBack() { super.onBackPressed(); }
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            fileCb.onReceiveValue(u != null ? new Uri[]{u} : null);
            fileCb = null;
        } else if (req == REQ_SAVE) {
            String t = pendingSave; pendingSave = null;
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            if (u == null || t == null) { js("onSaved", "cancelado"); return; }
            try (OutputStream os = getContentResolver().openOutputStream(u)) {
                if (os == null) throw new Exception("sem arquivo");
                os.write(t.getBytes(StandardCharsets.UTF_8));
                js("onSaved", "ok");
            } catch (Exception e) { js("onSaved", "erro"); }
        } else if (req == REQ_BT_ON) {
            if (res == RESULT_OK) ui.postDelayed(this::startScan, 700);
            else js("onError", "Ligue o Bluetooth do celular para conectar");
        }
    }
    // girar a tela não recria nada: a conexão continua
    @Override public void onConfigurationChanged(android.content.res.Configuration c) { super.onConfigurationChanged(c); }
    @Override protected void onDestroy() {
        userClosed = true;
        ui.removeCallbacksAndMessages(null);
        if (scanDlg != null && scanDlg.isShowing()) { try { scanDlg.dismiss(); } catch (Exception ignored) {} }
        if (gatt != null) { try { gatt.disconnect(); } catch (Exception ignored) {} gatt.close(); gatt = null; }
        super.onDestroy();
    }

    static String toHex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 255));
        return sb.toString();
    }
    static byte[] fromHex(String h) {
        h = h.replace(" ", "");
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
