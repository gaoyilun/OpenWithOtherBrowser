# OpenWithOtherBrowser R8 / ProGuard 规则
# ============ 通用保留 ============
# Parcelable CREATOR：kotlin-parcelize 生成的 CREATOR 混淆后仍需可反序列化
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# 对外 EXTRA 常量与核心组件：防止混淆导致跨组件（分享目标 / 多链接页）intent extra 失效
-keep class com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity { *; }
-keep class com.elleng.openwithotherbrowser.ui.BottomSheetActivity { *; }
-keep class com.elleng.openwithotherbrowser.data.LinkInfo { *; }

# Interconnect AIDL Stub 与服务（第三方 App 通过 AIDL 绑定，类名不可混淆）
-keep class app.linksheet.service.** { *; }
-keep class fe.linksheet.customtab.** { *; }

# ZXing 纯 API 调用，无反射；仅屏蔽无关告警
-dontwarn com.google.zxing.**

# 二维码编/解码保留规则（体积优化）：
# 本应用只用到 QR 这一条路径（见 QrImageDecoder / BaseResolveActivity），
# 而 zxing:core 还打包了大量用不到的格式解码器（oned 一维条码、aztec、datamatrix、pdf417、maxicode）。
# 原规则 `-keep class com.google.zxing.** { *; }` 把整个包全留下，白白增大 dex。
# 现收窄为：核心顶层类 + common + qrcode + multi.qrcode 整包保留，其余格式子包交回 R8 正常缩减。
# 说明：
#  - `com.google.zxing.*` 为单层通配，只匹配顶层核心类（BinaryBitmap / 各异常 / BarcodeFormat 等），不含子包。
#  - qrcode 内部 detector 链路较长，故 qrcode / multi.qrcode 整包保留以防 release 误剪闪退；
#    这条路径是闭环自包含的，不依赖 oned 等其它格式包。
-keep class com.google.zxing.* { *; }
-keep class com.google.zxing.common.** { *; }
-keep class com.google.zxing.qrcode.** { *; }
-keep class com.google.zxing.multi.qrcode.** { *; }

# Interconnect Parcelable 线格式（BaseParceledListSlice / StringParceledListSlice）：
# 第三方客户端按 LinkSheet 契约跨进程反序列化本类，类名与实现不可混淆/裁剪（审查 P2）
-keep class fe.linksheet.interconnect.** { *; }
