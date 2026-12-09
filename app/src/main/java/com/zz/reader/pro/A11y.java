package com.zz.reader.pro;

import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/** 给控件挂“转子操作”：读屏转到“操作”时能直接选，不用先找工具栏按钮 */
public class A11y {

    public static final int SPEAK = R.id.a11y_speak;
    public static final int ADD_BOOKMARK = R.id.a11y_add_bookmark;
    public static final int NEXT_PAGE = R.id.a11y_next_page;
    public static final int PREV_PAGE = R.id.a11y_prev_page;
    public static final int DELETE_BOOK = R.id.a11y_delete_book;
    public static final int MOVE_CATEGORY = R.id.a11y_move_category;
    public static final int DELETE_BOOKMARK = R.id.a11y_delete_bookmark;
    public static final int MARK_PARA = R.id.a11y_mark_para;
    public static final int NOTE_PARA = R.id.a11y_note_para;
    public static final int VIEW_NOTES = R.id.a11y_view_notes;
    /** 选区笔记：设起点、设终点、取消起点 */
    public static final int SEL_START = R.id.a11y_sel_start;
    public static final int SEL_END = R.id.a11y_sel_end;
    public static final int SEL_CLEAR = R.id.a11y_sel_clear;

    /**
     * 自定义动作编号必须落在 0x01000000 以上；低于这个范围会被系统当成"标准动作"校验，
     * 编号不合法时 addAction 直接抛 IllegalArgumentException（Invalid standard action id）。
     */
    public static final int PAGE_PREV = 0x01000001;
    public static final int PAGE_NEXT = 0x01000002;
    public static final int SPEAK_FROM_HERE = 0x01000003;
    public static final int SPEAK_STOP = 0x01000004;
    public static final int SHOW_TOOLS = 0x01000005;
    public static final int HIDE_TOOLS = 0x01000006;
    public static final int PLANE_SPEAK = 0x01000011;
    public static final int PLANE_NEXT = 0x01000012;
    public static final int PLANE_PREV = 0x01000013;

    public static class Act {
        int id;
        String label;
        Runnable run;
    }

    public static Act act(int id, String label, Runnable run) {
        Act a = new Act();
        a.id = id;
        a.label = label;
        a.run = run;
        return a;
    }

    private static final WeakHashMap<View, List<Act>> MAP = new WeakHashMap<>();

    private static class Del extends View.AccessibilityDelegate {
        private final View.AccessibilityDelegate base;
        private final Runnable onFocus;

        Del(View.AccessibilityDelegate base) {
            this(base, null);
        }

        Del(View.AccessibilityDelegate base, Runnable onFocus) {
            this.base = base;
            this.onFocus = onFocus;
        }

        @Override
        public void sendAccessibilityEvent(View host, int eventType) {
            if (base != null) base.sendAccessibilityEvent(host, eventType);
            else super.sendAccessibilityEvent(host, eventType);
            if (onFocus != null
                    && eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) {
                onFocus.run();
            }
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
            if (base != null) {
                base.onInitializeAccessibilityNodeInfo(host, info);
            } else {
                super.onInitializeAccessibilityNodeInfo(host, info);
            }
            List<Act> acts = MAP.get(host);
            if (acts == null) return;
            for (Act a : acts) {
                final AccessibilityNodeInfo.AccessibilityAction act =
                        new AccessibilityNodeInfo.AccessibilityAction(a.id, a.label);
                SysCompat.run("无障碍动作注册", () -> info.addAction(act));
            }
        }

        @Override
        public boolean performAccessibilityAction(View host, int action, Bundle args) {
            List<Act> acts = MAP.get(host);
            if (acts != null) {
                for (Act a : acts) {
                    if (a.id == action) {
                        a.run.run();
                        return true;
                    }
                }
            }
            if (base != null) return base.performAccessibilityAction(host, action, args);
            return super.performAccessibilityAction(host, action, args);
        }
    }

    /** base 是原来那个 delegate，可以是 null；会串起来不覆盖原行为 */
    /** 带“页末”回调的挂载：无障碍焦点落到这个节点时回调一次 */
    public static void attachPageEnd(View v, View.AccessibilityDelegate base, Runnable onFocus, Act... acts) {
        Del d = new Del(base, onFocus);
        MAP.put(v, java.util.Arrays.asList(acts));
        v.setAccessibilityDelegate(d);
    }

    public static void attach(View v, View.AccessibilityDelegate base, Act... acts) {
        if (v == null || acts == null || acts.length == 0) return;
        List<Act> list = new ArrayList<>();
        for (Act a : acts) if (a != null) list.add(a);
        MAP.put(v, list);
        v.setAccessibilityDelegate(new Del(base));
    }
}
