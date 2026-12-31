-keep class ru.avtoshield.vpn.engine.GoCoreNative { *; }
-keep class ru.avtoshield.vpn.model.** { *; }
# The code is open: readable names make the place of a crash clear without a map.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
