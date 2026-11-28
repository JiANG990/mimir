# 混淆规则（M1 release 未开启 minify，保留默认规则占位）
# kotlinx.serialization 使用反射/生成序列化器，后续开启 minify 时需要保留：
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class io.github.jiang990.mcpd.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.jiang990.mcpd.** {
    kotlinx.serialization.KSerializer serializer(...);
}
