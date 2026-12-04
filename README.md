# D4EXAM App — Android Examination Client

**Repository:** Native Android shell for D4EXAM  
**Type:** Android (WebView) app  
**Companion website:** [`d4exam-web`](https://github.com/amurunoghenetejiri/d4exam-web)

This app loads the live D4EXAM website and adds **device capabilities** required for secure exams on phones — especially **screen share monitoring**.

---

## What this app is for

Students and staff use the **same roles** as the website:

- **School Admin** — school setup and management  
- **Teacher / Examiner** — create and manage exams  
- **Departmental Officer** — live monitor students  
- **Student** — write CBT exams  

This repository is the **Android package**, not a separate product. All exam logic, questions, and dashboards live on the web platform; the app provides:

1. Full-screen WebView of `d4exam-platform.vercel.app` / production domain  
2. **MediaProjection screen capture** for exam monitoring (status-bar notification while sharing)  
3. Camera / microphone permission prompts  
4. Biometric / fingerprint app lock (where enabled)  
5. Local notifications for alerts  

---

## Screen share on Android

Browsers inside mobile WebViews often cannot use `getDisplayMedia`.  
The app bridges **native screen capture** to the web page so officers can see the student’s screen during an exam.

Flow:

1. Exam requires screen share → app shows system **“Share screen”** dialog  
2. User allows → foreground service shows **“Screen monitoring is active…”** in the status bar  
3. Frames are captured securely and exposed to the monitoring pipeline  

**You must install an APK built from this repo** for native share to work. A normal Chrome tab on Android is not enough for full monitoring.

---

## Building

1. Open the Android project (Android Studio / Gradle).  
2. Point WebView URLs at your deployed d4exam-web host if needed.  
3. Build a release APK/AAB and distribute to students.

Permissions (see `AndroidManifest.xml`): camera, microphone, notifications, foreground service (media projection), internet.

---

## Exam behaviour (same as web)

- Resume attempt after leave / power-off  
- Tab violation counts persist  
- Officer pause / terminate / submit apply live  
- Timer is absolute (`ends_at`), not frozen by backgrounding  

See **d4exam-web** README for full platform roles, school ID, and security rules.
