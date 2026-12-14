# Native/reflective inference engines.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class ai.onnxruntime.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# App settings and JSON/reflective model classes.
-keep class com.yg.frenchasr.core.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

