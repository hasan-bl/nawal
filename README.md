# نوال عيني

**يصف بالعربية بلا إنترنت.** تطبيق أندرويد يصف ما أمامك بكاميرا الهاتف، ويكتب ويصف وينطق بالعربية كلها، ويعمل بلا اتصال بنموذج محلي على الهاتف. مكتوب لمن يستخدم قارئ شاشة ولا يرى الشاشة.

الوصف، والنطق، والواجهة، والإعدادات: كلها بالعربية. وهذا هو الفرق: عربية كاملة تعمل بلا إنترنت، لا واجهة إنجليزية ولا وصف يحتاج اتصالاً.

## ما يفعله

- يصف ما تراه الكاميرا بجمل قصيرة بالعربية الفصحى، والأهم أولاً.
- يصف محتوى الشاشة نفسها: التطبيق المفتوح، والنص، والرسائل.
- ينطق الوصف بصوت الهاتف أو بصوت Gemini، ويحفظ آخر خمسين وصفاً كنص على الجهاز لتقرأها أو تنسخها إن تعذّر الصوت.
- يسأل: تكتب سؤالك أو تقوله، فيجيب عن الصورة التي أمامك.

## وضعان

- **بلا إنترنت:** بنموذج وصف محلي يُنزَّل مرة واحدة إلى الهاتف. لا مفتاح، ولا حساب، ولا اتصال. ولا يخرج شيء من الجهاز.
- **أونلاين:** بمفتاح Gemini خاص بك تضعه في الإعدادات. الصورة تُرسل إلى جوجل لوصفها.

## الإيماءات

- **ضغطتان على رفع الصوت:** بدء الفيديو وإيقافه.
- **ضغطتان على خفض الصوت:** وصف الشاشة.
- وصف الشاشة يعمل أيضاً من زر في الشاشة الرئيسية: «وصف الشاشة: مفعّل / متوقف».
- وكل الوظائف متاحة من أزرار الشاشة، فلا تحتاج الإيماءات.

> لا تعتمد عليها وحدها لعبور الطريق أو التعرف على الدواء أو حالات الطوارئ.

## التثبيت

1. نزّل ملف APK من صفحة الإصدارات: <https://github.com/hasan-bl/nawal/releases>
2. اسمح بالتثبيت من تطبيقات غير معروفة مرة واحدة.
3. اقبل فحص Play Protect إن ظهر.

التطبيق موقَّع بمفتاح ثابت، فالتحديثات تُثبَّت فوق بعضها بلا حذف.

## التحديثات

يفحص التطبيق مرة في اليوم عند الفتح، ويقرأ ملف الإصدار من هذا المستودع. وإن كان هناك أحدث يقول «يوجد إصدار جديد» ويظهر زر «تحديث» ينزّل الحزمة ويفتح شاشة التثبيت. لا شيء تفعله يدوياً.

## الخصوصية

- **بلا إنترنت:** لا يخرج شيء من الهاتف.
- **أونلاين:** الصورة تُرسل إلى خدمة Gemini بمفتاحك أنت، ولا يُرسل شيء إلى أي جهة أخرى. المفتاح محفوظ على الهاتف وحده.
- لا حساب، ولا تتبع، ولا إعلانات.

## ملاحظة

مشروع شخصي، لا يوجد في متجر تطبيقات، ورابط التنزيل هو هذا المستودع. المستودع يحتوي الحزم المبنية وملف الإصدار فقط، ولا يحتوي الشيفرة المصدرية.

---

# Nawal Aini (نوال عيني)

**Arabic description with no internet.** An Android app that describes what is in front of the camera in Arabic, with the interface, the description and the spoken output all in Arabic, and an offline mode that runs on a local model on the phone. Written for people who use a screen reader.

- **What it does:** describes the camera view and the phone screen in Modern Standard Arabic, speaks it, and keeps the last 50 descriptions as text on the device.
- **Two modes:** offline with a local model downloaded once (no key, no account, nothing leaves the phone), or online with your own Gemini API key (photos are sent to Google).
- **Gestures:** double volume-up starts and stops video; double volume-down describes the screen. Every function is also reachable from on-screen buttons.
- **Install:** download the APK from [Releases](https://github.com/hasan-bl/nawal/releases), allow installing from unknown apps once, accept the Play Protect prompt if shown.
- **Updates:** the app checks once a day and offers a «تحديث» button that downloads and opens the installer.

> Do not rely on it alone for crossing a road, identifying medicine, or emergencies.

Personal project, not a store app. This repository holds the built APKs and the version file only; the source code is not published here.

## المصدر

الكود الكامل للتطبيق في مجلد [`app/`](app/README.md): كيف يُبنى، وما يفعله كل ملف. كل إصدار يُنشر يُرفق مصدره هنا.
