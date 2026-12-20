# TangoSuite — إضافة موحّدة لتطبيق (Tango)

مشروع إضافة (Xposed / LSPatch) موحّدة بلغة (Java) بدون الحاجة إلى (Root)، يدمج إضافتين في تطبيق واحد جاهز للبناء السحابي عبر (GitHub Actions).

---

## ما تم إنجازه داخل المشروع

1. **تجاوز الشاشة السوداء (`DisableSecureHook.java`):** إزالة حماية (FLAG_SECURE) داخل التطبيق في الوضع المحلي لـ (LSPatch)، مع دعم (system_server) إذا استُخدمت مع (LSPosed) و(Root).
2. **فتح الصوت الداخلي لمسجّل الشاشة (`CallAudioHook.java`):** تحويل تصنيف صوت المكالمة إلى (USAGE_MEDIA) وتفعيل (ALLOW_CAPTURE_BY_ALL) لالتقاط صوت المكالمة على (Android 10+).
3. **تسجيل صوت الطرفين مباشرة بصيغة (WAV):**
   - صوت الطرف الآخر من (AudioTrack.write).
   - صوت الميكروفون الخاص بك من (AudioRecord.read).
   - تسجيل في خيط خلفي (`TrackRecorder.java`) لمنع تقطيع المكالمة.
4. **دمج تلقائي للطرفين (`WavMixer.java` + `CallAudioSessionManager.java`):** محاذاة التوقيت، معالجة اختلاف معدل العينات، ومحدد قمم ناعم لمنع التشويش (Clipping).
5. **بناء سحابي تلقائي (`.github/workflows/build.yml`):** يولّد ملف (app-debug.apk) موقّع وجاهز للتثبيت بدون تثبيت (Android Studio).
6. **إصلاح توافق البناء:** إزالة استدعاء `track.getMode()` غير الموجود في واجهة (Android SDK) الرسمية لتفادي فشل الترجمة.

---

## مكان حفظ التسجيلات

تُحفظ التسجيلات الأطول من ثانية واحدة تلقائيًا في:

```text
Downloads/TangoCallRec/
```

الملفات الناتجة لكل مكالمة:
- `tango_YYYYMMDD_HHmmss_both.wav` (المكالمة كاملة: الطرفين معًا).
- `tango_YYYYMMDD_HHmmss_remote_...wav` (صوت الطرف الآخر).
- `tango_YYYYMMDD_HHmmss_mic_...wav` (صوت الميكروفون).

*(المسار الاحتياطي إذا تعذّر التصدير إلى Downloads:)*

```text
Android/data/<tango-package>/files/TangoCallRec/
```

---

## طريقة النشر والبناء على (GitHub)

### الطريقة الأولى: من المتصفح
1. أنشئ مستودعًا جديدًا (New repository) على (GitHub) واتركه فارغًا (دون تحديد خيار إضافة README).
2. فك ضغط ملف المشروع ثم اسحب **محتويات مجلد `TangoSuite`** (وليس المجلد نفسه) عبر خيار (uploading an existing file)، ثم اضغط (Commit changes).
3. تأكد أن المسار `.github/workflows/build.yml` ظاهر داخل المستودع؛ إذا تجاهله المتصفح، أنشئه يدويًا عبر (Add file) ثم (Create new file) والصق محتواه.
4. افتح تبويب (Actions)، انتظر نجاح بناء `Build TangoSuite APK`، ثم حمّل `TangoSuite-debug-apk` من قسم (Artifacts) وفك ضغطه للحصول على `app-debug.apk`.

### الطريقة الثانية: عبر أوامر (Git)
افتح الطرفية (Terminal) داخل مجلد `TangoSuite` ونفّذ الأوامر التالية (بعد استبدال رابط مستودعك):

```bash
git init
git add .
git commit -m "Initial commit: TangoSuite unified module"
git branch -M main
git remote add origin https://github.com/USERNAME/REPO_NAME.git
git push -u origin main
```

---

## التخصيص والإعدادات

### تغيير الاسم ومعرّف الحزمة
- استبدل `YourName` باسمك داخل: `app/src/main/AndroidManifest.xml`.
- استبدل `com.myname.tangosuite` بمعرّفك داخل:
  - `app/build.gradle`
  - `app/proguard-rules.pro`
  - `app/src/main/assets/xposed_init`
  - `app/src/main/java/com/myname/tangosuite/ModuleConfig.java` (قيمة `MODULE_PKG`)
  - سطر `package` في جميع ملفات (`.java`) مع مطابقة اسم المجلد.

### مفاتيح التحكم (`ModuleConfig.java`)
- `ENABLE_DISABLE_FLAG_SECURE`: تعطيل (FLAG_SECURE).
- `ENABLE_USAGE_TO_MEDIA_REWRITE`: فتح مسجّل الشاشة للصوت الداخلي (اضبطه `false` إذا ظهر صدى في الميكروفون على السماعة الخارجية).
- `ENABLE_REMOTE_AUDIO_RECORDING`: تسجيل صوت الطرف الآخر.
- `ENABLE_MIC_AUDIO_RECORDING`: تسجيل صوت الميكروفون.
- `ENABLE_MIXED_BOTH_FILE`: حفظ ملف موحّد للطرفين.
- `STEREO_SPLIT_BOTH`: `false` لدمج (Mono) عادي، أو `true` لفصل (Stereo) (يسار مايك / يمين الطرف الآخر).
- `SAVE_SEPARATE_TRACKS`: الاحتفاظ بالملفات المنفصلة بجانب الملف المدمج.

---

## التشغيل على الهاتف

1. ثبّت `app-debug.apk` على الهاتف.
2. افتح (LSPatch) ورقّع تطبيق (Tango) في الوضع المحلي (Local) باختيار إضافة **Tango Suite** فقط.
3. أجرِ مكالمة قصيرة (أطول من 10 ثوانٍ) ثم أنهِ المكالمة وانتظر 3 إلى 5 ثوانٍ ليظهر إشعار الحفظ.
4. إذا لم تُحفظ ملفات، افحص سجل (LSPatch) وابحث عن الوسم `[TangoSuite]`؛ عدم ظهور `AudioTrack created` أو `AudioRecord created` يعني أن نسختك من (Tango) تستخدم محرك صوت (C++) أصلي (`OpenSL ES` / `AAudio`).
