package jp.rxja.cal;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import com.hoho.android.usbserial.driver.*;
import java.io.*;
import java.util.*;

public class MainActivity extends Activity {
    private static final int SAVE = 1, LOAD = 2;

    private static final class Field {
        final String label; final int off, bytes, min, max;
        Field(String l, int o, int b, int lo, int hi) { label = l; off = o; bytes = b; min = lo; max = hi; }
        int get(byte[] d) {
            if (bytes == 1) return d[off] & 255;
            int v = (d[off] & 255) | (d[off + 1] & 255) << 8;
            return min < 0 ? (short) v : v;
        }
        void set(byte[] d, int v) {
            d[off] = (byte) v;
            if (bytes == 2) d[off + 1] = (byte) (v >> 8);
        }
    }

    private final List<String> names = new ArrayList<>();
    private final List<List<Field>> sections = new ArrayList<>();
    private final List<EditText> inputs = new ArrayList<>();
    private byte[] original, edit;
    private boolean backedUp, busy;
    private int current;
    private TextView status;
    private LinearLayout form;
    private Spinner spinner;
    private Button read, save, load, write;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        buildSections();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setPadding(32, 32, 32, 32);
        status = new TextView(this);
        status.setText("本体を通常モードで起動し、USBで接続して「読み出し」を押してください");
        root.addView(status);
        read = button(root, "読み出し", v -> readRadio());
        save = button(root, "バックアップ保存", v -> pick(Intent.ACTION_CREATE_DOCUMENT, SAVE));
        load = button(root, "バックアップから復元(画面に反映)", v -> pick(Intent.ACTION_OPEN_DOCUMENT, LOAD));
        write = button(root, "変更を書き込む", v -> confirmWrite());
        spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == current) return;
                if (commit()) { current = pos; show(); } else spinner.setSelection(current);
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        root.addView(spinner);
        form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        root.addView(scroll);
        setContentView(root);
        enable();
    }

    private void buildSections() {
        add("周波数(水晶補正)", new Field("補正値", 0x188, 2, -1000, 1000));
        add("電池電圧", new Field("電圧補正値", 0x146, 2, 1500, 3500));
        for (int g = 0; g < 2; g++) {
            List<Field> f = new ArrayList<>();
            for (int i = 0; i < 4; i++) f.add(new Field("しきい値 " + (i + 1), (g == 0 ? 0xC8 : 0xC0) + i * 2, 2, 0, 65535));
            names.add("Sメーター " + (g == 0 ? "低い周波数帯" : "高い周波数帯"));
            sections.add(f);
        }
        String[] sq = {"RSSI 開", "RSSI 閉", "ノイズ 開", "ノイズ 閉", "グリッチ 閉", "グリッチ 開"};
        for (int g = 0; g < 2; g++)
            for (int level = 1; level <= 9; level++) {
                List<Field> f = new ArrayList<>();
                for (int i = 0; i < 6; i++)
                    f.add(new Field(sq[i], (g == 0 ? 0x60 : 0x00) + i * 16 + level, 1, 0, i == 2 || i == 3 ? 127 : 255));
                names.add("スケルチ " + (g == 0 ? "VHF " : "UHF ") + level);
                sections.add(f);
            }
        for (int t = 0; t < 2; t++) {
            List<Field> f = new ArrayList<>();
            for (int i = 0; i < 10; i++) f.add(new Field("レベル " + (i + 1), (t == 0 ? 0x150 : 0x168) + i * 2, 2, 0, 65535));
            names.add(t == 0 ? "VOX 開始しきい値" : "VOX 終了しきい値");
            sections.add(f);
        }
        names.add("受信ゲイン");
        sections.add(Arrays.asList(
                new Field("AF Rxゲイン", 0x18E, 1, 0, 63),
                new Field("AF DACゲイン", 0x18F, 1, 0, 15)));
    }

    private void add(String name, Field f) { names.add(name); sections.add(Collections.singletonList(f)); }

    private Button button(LinearLayout root, String text, View.OnClickListener l) {
        Button x = new Button(this);
        x.setText(text);
        x.setOnClickListener(l);
        root.addView(x);
        return x;
    }

    private void enable() {
        read.setEnabled(!busy);
        save.setEnabled(!busy && original != null);
        load.setEnabled(!busy && backedUp);
        write.setEnabled(!busy && backedUp);
        spinner.setEnabled(!busy);
    }

    private void show() {
        form.removeAllViews();
        inputs.clear();
        if (edit == null) return;
        for (Field f : sections.get(current)) {
            TextView t = new TextView(this);
            t.setText(f.label + "（読み出し時: " + f.get(original) + "、範囲 " + f.min + "〜" + f.max + "）");
            EditText e = new EditText(this);
            e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
            e.setText(String.valueOf(f.get(edit)));
            form.addView(t);
            form.addView(e);
            inputs.add(e);
        }
        if (current == 1) batteryHelper();
    }

    private void batteryHelper() {
        EditText shown = decimal("本体の表示電圧 (V)"), real = decimal("テスターの実測電圧 (V)");
        button(form, "補正値を計算", v -> {
            try {
                double s = Double.parseDouble(shown.getText().toString());
                double r = Double.parseDouble(real.getText().toString());
                if (s < 5 || s > 10 || r < 5 || r > 10) throw new NumberFormatException();
                int old = sections.get(1).get(0).get(original);
                inputs.get(0).setText(String.valueOf(Math.round(old * s / r)));
            } catch (NumberFormatException ex) { toast("電圧は5〜10Vで入力してください"); }
        });
    }

    private EditText decimal(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        form.addView(e);
        return e;
    }

    /** Copy the visible inputs into the edit buffer. */
    private boolean commit() {
        if (edit == null) return true;
        List<Field> fs = sections.get(current);
        for (int i = 0; i < inputs.size(); i++) {
            Field f = fs.get(i);
            try {
                int v = Integer.parseInt(inputs.get(i).getText().toString().trim());
                if (v == f.get(edit)) continue;
                if (v < f.min || v > f.max) throw new NumberFormatException();
                f.set(edit, v);
            } catch (NumberFormatException ex) { toast(f.label + " が範囲外です"); return false; }
        }
        return true;
    }

    private interface Job { String run(Radio r) throws Exception; }

    private void withRadio(Job job) {
        UsbManager m = (UsbManager) getSystemService(USB_SERVICE);
        UsbSerialDriver found = null;
        for (UsbDevice d : m.getDeviceList().values()) {
            found = d.getVendorId() == 0x36b7 ? new CdcAcmSerialDriver(d) : UsbSerialProber.getDefaultProber().probeDevice(d);
            if (found != null) break;
        }
        if (found == null) { toast("USB機器が見つかりません"); return; }
        if (!m.hasPermission(found.getDevice())) {
            m.requestPermission(found.getDevice(), PendingIntent.getBroadcast(this, 0,
                    new Intent("jp.rxja.cal.USB").setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE));
            status.setText("USBを許可してから、もう一度ボタンを押してください");
            return;
        }
        UsbSerialDriver driver = found;
        busy = true; enable(); status.setText("通信中… ケーブルを抜かないでください");
        new Thread(() -> {
            String msg;
            try (Radio r = new Radio(driver, m.openDevice(driver.getDevice()))) { msg = job.run(r); }
            catch (Exception ex) { msg = "失敗: " + ex.getMessage(); }
            String result = msg;
            runOnUiThread(() -> { busy = false; enable(); show(); status.setText(result); });
        }).start();
    }

    private void readRadio() {
        withRadio(r -> {
            byte[] data = r.readAll();
            if (!Arrays.equals(data, r.readAll())) throw new IOException("2回の読み出しが一致しません");
            boolean blank = true;
            for (byte x : data) if (x != (byte) 0xFF && x != 0) blank = false;
            if (blank) throw new IOException("校正データが空です");
            runOnUiThread(() -> { original = data; edit = data.clone(); backedUp = false; });
            return "読み出し完了 (" + r.version + ")。まずバックアップを保存してください";
        });
    }

    /** 0xD0..0x13F is TX power and is never written. */
    private static boolean writable(int o) { return o < 0xD0 || o >= 0x140; }

    private void confirmWrite() {
        if (!commit()) return;
        List<Integer> blocks = new ArrayList<>();
        for (int o = 0; o < Radio.SIZE; o += 8)
            if (writable(o) && !Arrays.equals(Arrays.copyOfRange(original, o, o + 8), Arrays.copyOfRange(edit, o, o + 8)))
                blocks.add(o);
        if (blocks.isEmpty()) { toast("変更はありません"); return; }
        byte[] before = original.clone(), after = edit.clone();
        new AlertDialog.Builder(this)
            .setMessage(blocks.size() + " ブロックを書き込みます。読み出した本体と同じものを接続していますか？")
            .setNegativeButton("中止", null)
            .setPositiveButton("書き込む", (d, w) -> withRadio(r -> {
                if (!Arrays.equals(r.readAll(), before)) throw new IOException("本体の内容が読み出し時と違います。読み出し直してください");
                for (int o : blocks) r.write8(o, Arrays.copyOfRange(after, o, o + 8));
                byte[] check = r.readAll();
                for (int o : blocks)
                    if (!Arrays.equals(Arrays.copyOfRange(check, o, o + 8), Arrays.copyOfRange(after, o, o + 8)))
                        throw new IOException("照合に失敗しました。バックアップから復元してください");
                runOnUiThread(() -> { original = check; edit = check.clone(); });
                return "書き込みと照合が完了しました。本体の電源を入れ直してください";
            })).show();
    }

    private void pick(String action, int code) {
        if (code == SAVE && original == null) return;
        Intent i = new Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream");
        if (code == SAVE) i.putExtra(Intent.EXTRA_TITLE, "calibration-" + System.currentTimeMillis() + ".dat");
        startActivityForResult(i, code);
    }

    @Override protected void onActivityResult(int code, int result, Intent i) {
        if (result != RESULT_OK || i == null || original == null) return;
        Uri uri = i.getData();
        try {
            if (code == SAVE) {
                try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) { o.write(original); }
                backedUp = true;
                status.setText("バックアップを保存しました。ファイル名に個体名を付けておくと安全です");
            } else {
                byte[] d = new byte[Radio.SIZE];
                try (DataInputStream in = new DataInputStream(getContentResolver().openInputStream(uri))) {
                    in.readFully(d);
                    if (in.read() != -1) throw new IOException("512バイトではありません");
                }
                for (int o = 0; o < Radio.SIZE; o++) if (writable(o)) edit[o] = d[o];
                show();
                status.setText("復元内容を反映しました。「変更を書き込む」で本体に書き込みます");
            }
        } catch (IOException ex) { status.setText("ファイルエラー: " + ex.getMessage()); }
        enable();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
