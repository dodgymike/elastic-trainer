# R8 rules for the release build (D27). kotlinx.serialization and AndroidX ship their own consumer
# rules; these keep what the app itself looks up by name or reflection.

# kotlinx.serialization: keep generated serializers and the Companion.serializer() lookups.
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.**
-keepclassmembers @kotlinx.serialization.Serializable class com.elasticninja.trainer.** {
    static ** Companion;
    static **$Companion Companion;
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class com.elasticninja.trainer.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.elasticninja.trainer.**$$serializer { *; }
-keepnames @kotlinx.serialization.Serializable class com.elasticninja.trainer.**

# Manifest entries (Application, Activity, the foreground TimerService) are kept by AGP; keep the
# service's names too so its intent actions and notification stay stable.
-keep class com.elasticninja.trainer.timer.TimerService { *; }

# Generated handover assets are read by file name from assets/ (never shrunk), so need no rule.
