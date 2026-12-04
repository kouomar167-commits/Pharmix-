# فارميكس: خطوات التجهيز والمشاركة

## 1) استبدال الملفات في مشروعك
انسخ محتويات مجلد `app/` فوق نظيره في مشروع Android Studio:
- `app/build.gradle.kts`
- `app/proguard-rules.pro`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/java/com/pharmix/app/MainActivity.kt`
- `app/src/main/res/` (الأيقونة، الإعدادات، النصوص)

ملف الويب يبقى في `app/src/main/assets/index.html`.

## 2) إنشاء مفتاح التوقيع (مرة واحدة فقط)
```
keytool -genkeypair -v -keystore pharmix-release.jks -alias pharmix \
  -keyalg RSA -keysize 2048 -validity 10000
```
ضع الملف `pharmix-release.jks` في جذر المشروع (بجانب `settings.gradle.kts`)،
وانسخ `keystore.properties.example` إلى `keystore.properties` واملأه.
**احتفظ بنسخة احتياطية من المفتاح وكلمة المرور؛ فقدانهما يمنع تحديث التطبيق لاحقًا.**
لا ترفع هذين الملفين إلى Git.

## 3) البناء
- ملف APK للمشاركة المباشرة (واتساب/رابط): `./gradlew assembleRelease`
  الناتج: `app/build/outputs/apk/release/app-release.apk`
- ملف AAB لمتجر Google Play: `./gradlew bundleRelease`

## 4) قائمة فحص قبل المشاركة (على جهاز حقيقي)
- [ ] التطبيق يفتح ويعرض الواجهة وتعمل المزامنة مع Firebase
- [ ] اختيار ملف Excel/JSON واستيراده
- [ ] تصدير Excel/JSON ويظهر الملف في التنزيلات
- [ ] زر الواتساب والاتصال
- [ ] الطباعة
- [ ] الكاميرا/الباركود (إن وُجد)
- [ ] زر الرجوع: ضغطتان للخروج
- [ ] جرّب نسخة release (وليس debug) لأن ProGuard قد يكشف مشاكل

## ملاحظات مهمة
- تم تعطيل النسخ الاحتياطي التلقائي (`allowBackup=false`) لحماية بيانات الصيدلية؛
  لذلك احرص على وجود تصدير JSON دوري داخل التطبيق.
- الاتصال بـ http غير مسموح؛ إن احتجته لعنوان محدد عدّل `res/xml/network_security_config.xml`.
- لمعالجة زر الرجوع داخل الصفحة عرّف: `window.onAndroidBack = () => { /* أغلق النافذة */ return true; }`
- روابط الإنترنت الخارجية تُفتح في المتصفح وليس داخل التطبيق.
