# R8 full mode strips generic Signature metadata unless preserved; Gson requires it for List<T> fields
# in SavedChat, ModelSetupPlan, SpeechModelSpec, and PhoneLibraryIndex.
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

-keep class com.google.ai.edge.litertlm.** { *; }
-keep class app.pocket.local.LocalOrtNative { *; }
-keep class app.pocket.local.LocalOrtTensor { *; }
-keep class app.pocket.local.WorldNative { *; }
-keep class app.pocket.local.WoofNative { *; }
-keep class app.pocket.local.LlamaNative { *; }
-keep interface app.pocket.local.LlamaTextListener { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
-keep class app.pocket.local.SpeechModelSpec { *; }
-keep class app.pocket.local.SpeechModelFile { *; }
-keep class app.pocket.local.SpeechVoice { *; }
-keep class app.pocket.local.BlueG2p { *; }
-keep class app.pocket.local.NativeDiffusion { *; }
-keep class app.pocket.local.MirageNative { *; }
-keep interface app.pocket.local.NativeProgressListener { *; }
-keep class app.pocket.local.ModelSetupPlan { *; }
-keep class app.pocket.local.RemoteModelFile { *; }
-keep class app.pocket.local.PhoneLibraryIndex { *; }
-keep class app.pocket.local.IndexedModelSource { *; }
-keep class app.pocket.local.PhoneModelSource { *; }
-keep class app.pocket.local.PhoneModelScan { *; }
-keep class app.pocket.local.FoundPhoneModel { *; }
-keep enum app.pocket.local.PhoneModelKind { *; }
-keepclassmembers class app.pocket.local.ImageGenerationService { public void onProgress(int, int); }

-keep class app.pocket.local.SavedChat { *; }
-keep class app.pocket.local.ChatLine { *; }
-keep enum app.pocket.local.ModelRole { *; }

-keep class app.pocket.local.GenerationMetrics { *; }
# Native Woof JNI calls isCancelled() on SpeechCancellation.
-keep class app.pocket.local.SpeechCancellation { public *; }
