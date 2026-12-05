# ZONE Player — مشغّل أصلي لأندرويد

مشغّل مبني على **ExoPlayer (Media3)** يرسل أي هيدرز (Referer / Origin / User-Agent / Cookie / أي شي) **من الجهاز مباشرة** للمصدر،
بدون بروكسي وبدون قيود المتصفح (CORS، حجب http، منع الهيدرز).

## المبدأ: APK مرة وحدة

| الطبقة | وين تعيش | تحتاج APK جديد؟ |
|---|---|---|
| المشغّل (شبكة، هيدرز، DRM، صيغ، مسارات) | داخل التطبيق (Kotlin) | **نعم**، لكن هو الجزء المستقر |
| الواجهة (التصميم، الأزرار، الصفحات، المنطق) | ملفات ويب على موقعك (`ui_url`) | **لا**، ترفعها وتتحدّث فوراً |
| إعدادات التشغيل (روابط، هيدرز، مفاتيح) | قاعدة بياناتك | **لا** |

لو الواجهة البعيدة ما اشتغلت (نت، خطأ، مهلة 12 ثانية) يرجع التطبيق تلقائياً للواجهة المدمجة (`assets/ui/`).

## البناء (مرة وحدة)

1. أنشئ مستودع GitHub جديد وارفع محتويات هذا المجلد (الجذر = جذر المستودع).
2. Actions ← **Create signing key** ← Run. انسخ النص من صفحة الملخص وخزّنه Secret باسم `ZONE_KEYSTORE_B64`
   (تقدر تستخدم نفس قيمة مشروع التلفزيون)، ثم احذف الـ run.
3. Actions ← **Build Player APK** ← Run workflow.
   - `ui_url`: اتركه فاضي الحين (واجهة مدمجة). لاحقاً حط رابط واجهتك `https://...`.
4. نزّل `ZONE-Player` من Artifacts وثبّته.

## التجربة

افتح التطبيق ← **إعداد التشغيل** ← الصق الرابط وحدد الهيدرز ← **فحص الرابط** (يعرض الحالة والهيدرز المرسلة والمستلمة)
ثم **تشغيل**. تبويب «تشخيص» فيه السجل الكامل. أخطاء المصدر تظهر برمزها الحقيقي (403، 404، مهلة...) مع شرح.

فتح مباشر من تطبيق/صفحة آخر (Deep link):
`zoneplayer://play?url=...&ref=...&origin=...&ua=...&type=hls&key=kid:key`

## شكل إعداد التشغيل (`Zone.load(cfg)`)

```json
{
  "url": "https://...",
  "type": "auto | hls | dash | ts | mp4 | ss",
  "referer": "", "origin": "", "userAgent": "",
  "headers": { "Cookie": "a=b" },
  "hostHeaders": { "*.cdn.example.com": { "X-Token": "..." } },
  "drm": { "type": "clearkey | widevine | playready", "key": "kid:key,kid2:key2",
           "licenseUrl": "", "licenseHeaders": {} },
  "subtitles": [ { "url": "...", "lang": "ar", "label": "عربي" } ],
  "startMs": 0,
  "options": {
    "cookies": true, "insecureTls": false, "ipv4Only": false, "http11": false, "verbose": false,
    "maxRetries": 3, "maxHeight": 0,
    "connectTimeoutMs": 10000, "readTimeoutMs": 20000,
    "minBufferMs": 15000, "maxBufferMs": 50000, "bufferForPlaybackMs": 1500, "rebufferMs": 3000
  }
}
```

- الهيدرز تُرسل مع **كل** الطلبات: المانفست، المقاطع، مفاتيح التشفير، والتحويلات (redirect).
- `type: auto`: من الامتداد، وإذا غير معروف يفحص المحتوى (`#EXTM3U` ← HLS، `<MPD` ← DASH، بايت `0x47` ← TS)، وإذا فشل يجرّب الأنواع الأخرى تلقائياً.
- روابط Xtream الخام (`/user/pass/123`) تُعامل TS مباشرة.

## الأحداث (`Zone.on(name, fn)`)

`state` (idle/loading/buffering/ready/ended/retrying/error) · `time` (pos, dur, buf, live, bw, vbr, w, h, dropped) ·
`error` (code, name, status, url, chain) · `tracks` · `log` · `probe` · `pip` · `intent`

## الأوامر

`load play pause toggle stop seekTo seekBy goLive setSpeed setVolume setMuted setResize selectTrack setMaxHeight`
`probe state time tracks logs clearLogs info launchUrl` · `setUiUrl reloadUi useBundledUi setPauseInBackground setTexture setOrientation pip exit copy`

## الربط مع مشروع ZONE الحالي

1. ضع `zone-bridge.js` في موقعك وحمّله في `player.html`.
2. بالمشغّل الحالي: إذا `Zone.native` صحيح، مرّر الصف مباشرة بدل hls.js:

```js
if (window.Zone && Zone.native) {
  Zone.load(Zone.fromSource(sourceRow));   // sourceRow = صف match_sources (req_referer, req_origin, req_user_agent, drm_key...)
} else {
  /* المشغّل الحالي بالمتصفح */
}
```

3. اجعل خلفية صفحتك `transparent` أثناء التشغيل (الفيديو يظهر خلف الواجهة).
4. حط رابط الصفحة بخيار `ui_url` عند البناء، أو من تبويب إعدادات داخل التطبيق.

## الأمان

- الجسر `ZonePlayer` يعمل فقط للصفحات الموثوقة: الواجهة المدمجة ونطاق `ui_url` (https) و`trusted_hosts`. أي تنقّل خارجها يُمنع.
- لا ترفع مفاتيح DRM لصفحات عامة: `get-sources` عندك يمرّرها فقط بجلسة صالحة، حافظ على ذلك.

## حدود معروفة

- يعمل بتطبيق الأندرويد فقط (الميني اب داخل تيليجرام يبقى بالمتصفح).
- FairPlay غير مدعوم على أندرويد. Widevine L1 يعتمد على الجهاز.
- لو الفيديو ظهر أسود خلف الواجهة على جهاز معيّن: الإعدادات ← وضع TextureView.
- لم يتم تجميع المشروع داخل بيئة التطوير هنا؛ أول بناء على GitHub قد يظهر خطأ تجميع بسيط. أرسل سجل البناء وأصلحه.
