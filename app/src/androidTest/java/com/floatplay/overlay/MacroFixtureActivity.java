package com.floatplay.overlay;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MacroFixtureActivity extends Activity {
    private int archives;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra("showThreadList", false)) {
            showThreadList();
            return;
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(16, 150, 16, 0);
        TextView count = new TextView(this);
        count.setText("Archives: 0");
        root.addView(count);

        Button opener = new Button(this);
        opener.setText("Thread actions");
        opener.setAllCaps(false);
        opener.setOnClickListener(anchor -> {
            if (getIntent().getBooleanExtra("nonFocusableMenu", false)) {
                Button archive = new Button(this);
                archive.setText("Archive");
                archive.setAllCaps(false);
                int width = Math.round(160 * getResources().getDisplayMetrics().density);
                PopupWindow menu = new PopupWindow(archive, width, -2, false);
                menu.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
                archive.setOnClickListener(item -> {
                    count.setText("Archives: " + ++archives);
                    menu.dismiss();
                });
                menu.showAsDropDown(anchor);
                return;
            }
            PopupMenu popup = new PopupMenu(this, anchor);
            popup.getMenu().add("Archive");
            popup.setOnMenuItemClickListener(item -> {
                archives++;
                count.setText("Archives: " + archives);
                return true;
            });
            popup.show();
        });
        root.addView(opener);

        Button move = new Button(this);
        move.setText("Move menu");
        move.setAllCaps(false);
        move.setOnClickListener(view -> {
            LinearLayout.LayoutParams position = (LinearLayout.LayoutParams) opener.getLayoutParams();
            position.leftMargin = 160;
            position.topMargin = 75;
            opener.setLayoutParams(position);
        });
        root.addView(move);

        EditText prompt = new EditText(this);
        prompt.setContentDescription("Prompt field");
        prompt.setText("Draft ");
        root.addView(prompt);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        setContentView(root);
    }

    private void showThreadList() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(16, 150, 16, 0);
        TextView count = new TextView(this);
        count.setText("Archives: 0");
        root.addView(count);
        TextView history = new TextView(this);
        root.addView(history);

        List<String> threads = new ArrayList<>();
        for (int index = 1; index <= 40; index++) {
            threads.add(String.format(Locale.ROOT, "Thread %02d", index));
        }
        List<String> archived = new ArrayList<>();
        ListView list = new ListView(this);
        list.setId(android.R.id.list);
        list.setContentDescription("Fixture threads");
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, threads);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            String thread = adapter.getItem(position);
            archived.add(thread);
            adapter.remove(thread);
            count.setText("Archives: " + archived.size());
            history.setText(String.join(", ", archived));
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
    }
}
