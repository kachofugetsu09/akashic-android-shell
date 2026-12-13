package com.akashic.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Independent ground truth for the local recorder. All controls deliberately have no resource ID. */
public class TraceFixtureActivity extends Activity {
    private TextView result;
    private int count;

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        markDown(event);
        return super.dispatchTouchEvent(event);
    }

    private void markDown(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) log("down " + event.getEventTime());
    }

    private void log(String action) {
        String line = SystemClock.uptimeMillis() + "\t" + action + "\n";
        try (FileOutputStream out = openFileOutput("truth.tsv", MODE_APPEND)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private TextView label(String text) {
        TextView v = new TextView(this);
        v.setTextSize(18);
        v.setText(text);
        return v;
    }

    private Button button(String title, Runnable action) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(v -> { log("click " + title); action.run(); });
        return b;
    }

    private void menu() {
        AlertDialog chooser = new AlertDialog.Builder(this).setTitle("选择时长")
            .setItems(new String[]{"30 分钟", "60 分钟", "取消定时"}, (dialog, index) -> {
                log("option " + index);
                String value = new String[]{"剩余 29:59", "剩余 59:59", "未设置定时"}[index];
                result.postDelayed(() -> { result.setText(value); log("state " + value); }, 130);
            }).create();
        chooser.getListView().setOnTouchListener((v, event) -> { markDown(event); return false; });
        chooser.show();
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        log("start");
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(25, 270, 25, 100);
        page.setFocusableInTouchMode(true);
        page.addView(label("Observation lab · 无资源 ID"));
        result = label("未设置定时");
        page.addView(result);
        page.addView(button("定时设置", this::menu));
        Button pulse = button("Pulse", () -> result.setText("累计 " + (++count)));
        pulse.setOnLongClickListener(v -> {
            log("long Pulse");
            result.setText("长按已确认");
            return true;
        });
        page.addView(pulse);
        CheckBox check = new CheckBox(this);
        check.setText("提醒");
        check.setOnCheckedChangeListener((v, checked) -> log("check " + checked));
        page.addView(check);
        EditText query = new EditText(this);
        query.setHint("测试搜索");
        query.setSingleLine(true);
        page.addView(query);
        page.addView(button("显示测试结果", () -> {
            page.requestFocus();
            result.setText("搜索结果 · " + query.getText());
            log("shown");
        }));
        EditText password = new EditText(this);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setText("never-record-fixture-field");
        page.addView(password);
        for (int i = 0; i < 35; i++) {
            String card = "Card " + i + " · “带标点的标题”";
            LinearLayout group = new LinearLayout(this);
            group.setOrientation(LinearLayout.VERTICAL);
            group.addView(label(card));
            group.addView(label("段落（" + i + "）\n第二行 · 🌙"));
            group.addView(button("Open", () -> { log("card " + card); result.setText(card); }));
            page.addView(group);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> log("scroll " + y));
        setContentView(scroll);
    }
}
