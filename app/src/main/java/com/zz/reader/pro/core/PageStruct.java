package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 一页的结构化识别结果：每行文字带坐标、属于哪个版面区块，外加什么位置是插图。
 * 导出 EPUB 时按这个结构排版，跟屏幕上读到的是同一套阅读顺序。
 */
public class PageStruct {

    public int width, height;

    public static class Line {
        public float x0, y0, x1, y1;
        public String text;
        public int block;
    }

    public static class Rect {
        public float x0, y0, x1, y1;

        public Rect(float x0, float y0, float x1, float y1) {
            this.x0 = x0; this.y0 = y0; this.x1 = x1; this.y1 = y1;
        }

        public float w() { return x1 - x0; }
        public float h() { return y1 - y0; }
    }

    public final List<Line> lines = new ArrayList<>();
    public final List<Rect> blocks = new ArrayList<>();
    public final List<Rect> pics = new ArrayList<>();
}
