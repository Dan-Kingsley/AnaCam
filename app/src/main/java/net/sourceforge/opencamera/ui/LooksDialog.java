package net.sourceforge.opencamera.ui;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.looks.Look;
import net.sourceforge.opencamera.looks.LookManager;

import java.util.List;

/** The Looks panel: choose the look to apply (Default for none), long press a look to remove it, and import more.
 */
public class LooksDialog {
    private final MainActivity main_activity;
    private Dialog dialog;
    private GridLayout grid;
    private TextView hint;
    private boolean remove_mode;

    public LooksDialog(MainActivity main_activity) {
        this.main_activity = main_activity;
    }

    private int dp(int v) {
        return Math.round(v * main_activity.getResources().getDisplayMetrics().density);
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    public void show() {
        LinearLayout root = new LinearLayout(main_activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(8));

        TextView title = new TextView(main_activity);
        title.setText(R.string.looks);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        hint = new TextView(main_activity);
        hint.setTextColor(Color.LTGRAY);
        hint.setTextSize(12);
        hint.setPadding(0, dp(2), 0, dp(8));
        root.addView(hint);

        ScrollView scroll = new ScrollView(main_activity);
        grid = new GridLayout(main_activity);
        grid.setColumnCount(3);
        scroll.addView(grid);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        LinearLayout bottom = new LinearLayout(main_activity);
        bottom.setGravity(Gravity.END);
        Button import_button = new Button(main_activity);
        import_button.setText(R.string.looks_import);
        import_button.setAllCaps(false);
        import_button.setTextSize(12);
        import_button.setMinHeight(0);
        import_button.setMinimumHeight(0);
        import_button.setPadding(dp(14), dp(4), dp(14), dp(4));
        import_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.chooseLooksFile();
            }
        });
        bottom.addView(import_button, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        root.addView(bottom);

        remove_mode = false;
        refresh();

        AlertDialog.Builder builder = new AlertDialog.Builder(main_activity);
        builder.setView(root);
        dialog = builder.create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                dialog = null;
            }
        });
        dialog.show();
        // limit the height, so there's room to see the viewfinder behind
        if( dialog.getWindow() != null ) {
            int h = (int)(main_activity.getResources().getDisplayMetrics().heightPixels * 0.85f);
            int w = (int)(Math.min(main_activity.getResources().getDisplayMetrics().widthPixels * 0.9f, dp(640)));
            dialog.getWindow().setLayout(w, Math.min(h, dp(420)));
        }
    }

    /** Rebuilds the list (e.g., after an import).
     */
    public void refresh() {
        if( grid == null )
            return;
        grid.removeAllViews();
        List<Look> looks = LookManager.list(main_activity);
        String selected = LookManager.getSelectedId();
        if( LookManager.get(main_activity, selected) == null )
            selected = "";
        addChip(null, selected.isEmpty());
        for(Look look : looks)
            addChip(look, look.id.equals(selected));
        hint.setText(looks.isEmpty() ? R.string.looks_empty_hint : R.string.looks_hint);
    }

    private void addChip(final Look look, boolean selected) {
        FrameLayout frame = new FrameLayout(main_activity);
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1.0f));
        lp.width = 0;
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        frame.setLayoutParams(lp);

        TextView label = new TextView(main_activity);
        label.setText(look == null ? main_activity.getString(R.string.looks_default) : look.name);
        label.setTextColor(Color.WHITE);
        label.setTextSize(14);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(selected ? Color.argb(255, 33, 120, 190) : Color.argb(255, 70, 70, 70));
        if( selected )
            bg.setStroke(dp(2), Color.WHITE);
        label.setBackground(bg);
        frame.addView(label, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        label.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( remove_mode ) {
                    remove_mode = false;
                    refresh();
                    return;
                }
                LookManager.select(main_activity, look == null ? "" : look.id);
                if( dialog != null )
                    dialog.dismiss();
            }
        });
        if( look != null ) {
            label.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    remove_mode = true;
                    refresh();
                    return true;
                }
            });
            if( remove_mode ) {
                TextView x = new TextView(main_activity);
                x.setText("✕");
                x.setTextColor(Color.WHITE);
                x.setTextSize(13);
                x.setGravity(Gravity.CENTER);
                GradientDrawable xbg = new GradientDrawable();
                xbg.setShape(GradientDrawable.OVAL);
                xbg.setColor(Color.argb(255, 200, 50, 50));
                x.setBackground(xbg);
                FrameLayout.LayoutParams xlp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END);
                x.setLayoutParams(xlp);
                x.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        LookManager.remove(main_activity, look.id);
                        Toast.makeText(main_activity, main_activity.getString(R.string.looks_removed, look.name), Toast.LENGTH_SHORT).show();
                        refresh();
                    }
                });
                frame.addView(x);
            }
        }
        grid.addView(frame);
    }
}
