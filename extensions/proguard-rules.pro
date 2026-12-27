# Minimal keep rules for Morphe extension DEX merging.
-dontwarn android.**
-dontwarn androidx.**
-dontobfuscate
-repackageclasses 'me.rukh.ytm.cardj.internal'

# Keep all Rukh Car DJ extension classes and bridge interface methods referenced by injected smali.
-keep class me.rukh.ytm.cardj.** { *; }
