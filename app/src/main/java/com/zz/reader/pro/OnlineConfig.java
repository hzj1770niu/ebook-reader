package com.zz.reader.pro;

/**
 * 打包时预置的在线识别 Key。
 * 公开发布（GitHub）的包这两个值必须是空的，谁用谁自己填。
 * 带配置的本机版装上以后，首次启动会把它写进本地设置，之后一律读本地那份，
 * 所以以后换成空配置的包升级安装，本地配置照样还在。
 */
public final class OnlineConfig {

    private OnlineConfig() {
    }

    public static final String AK = "";
    public static final String SK = "";
}
