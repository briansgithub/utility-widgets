package com.floatplay.overlay;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

public final class MacroFixtureActivity extends Activity {
    private int archives;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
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
}
