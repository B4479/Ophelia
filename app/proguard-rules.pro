# Use R8 as a shrinker only. Reflection in Android PDFBox, ML Kit, ONNX and
# the local JNI callbacks must keep class names and entry points intact.
-dontobfuscate
-dontoptimize
-keep class !org.bouncycastle.est.**,** { *; }

# The PDF reader requires CMS/PKIX, but no application path uses the EST
# network client. Fail the release build if that dependency ever becomes live.
-checkdiscard class org.bouncycastle.est.**

# Android PDFBox checks for this optional JPEG 2000 codec via Class.forName.
# Ophelia extracts PDF text and uses Android PdfRenderer for page images.
# It does not encode JPX images or ship the optional native codec.
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
