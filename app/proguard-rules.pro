# jump3r（MP3 エンコーダー）の javax.sound を使う部分は Android では使わない（低レベル API のみ使用）
-dontwarn javax.sound.**
-dontwarn de.sciss.jump3r.**

# 落ちたときの記録（[crash]）で、どのファイルの何行目かが分かるようにする（版179）
-keepattributes SourceFile,LineNumberTable
-keepnames class jp.tokan.bitperfect.**
