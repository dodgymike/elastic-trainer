# R8 rules for the release build (D27). kotlinx.serialization, AndroidX and Compose ship their own consumer
# rules, and AGP keeps manifest components (the Application, MainActivity and the foreground TimerService).
# Generated handover assets are read by file name from assets/, which R8 and resource shrinking never touch.

# The app's own exceptions are shown by simpleName on the load-error screen and in logs; keep their names.
-keepnames class com.elasticninja.trainer.** extends java.lang.Throwable

# Belt-and-braces: the bundled kotlinx.serialization rules already keep these; kept explicitly so a library
# update that changes its rules cannot silently break loading the saved progress and programmes.
-keep,includedescriptorclasses class com.elasticninja.trainer.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.elasticninja.trainer.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

# Credential Manager finds its Play services provider by reflection (the androidx.credentials setup guide's rule).
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** {
  *;
}
