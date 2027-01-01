# راه‌اندازی سمت ایجنت — Ai Massages

این پوشه کامل است: Muse یا هر ایجنت دیگری به محض دریافتش می‌تواند همه‌چیز را نصب کند.

## نصب خودکار (یک دستور)
```bash
bash agent-setup/install.sh
```
انجام می‌دهد: کپی سورس در `~/workspace/textbee-rebuild`، ساخت MCP با cargo (اگر هست)، نصب کانکتور در `~/workspace/custom-connectors/custom.sms-peer` و اسکیل در `~/workspace/custom-skills/sms-peer`، راه‌اندازی دیمن اتصال دائمی و نصب hook پاسخ‌گوی تب ایجنت.

## رله Cloudflare (حساب خودت)
رله‌های عمومی Nostr بدون هیچ کاری کار می‌کنند. برای مسیر اصلی مطمئن (مخصوصاً اینترنت ایران بدون فیلترشکن) Worker رایگان روی حساب Cloudflare خودت مستقر کن:
```bash
CLOUDFLARE_API_TOKEN=<توکن با مجوز Workers Scripts:Edit> \
CLOUDFLARE_ACCOUNT_ID=<شناسه حساب> \
bash agent-setup/install.sh --with-cloudflare
```
یا دستی: `cd cloudflare-relay && npx wrangler deploy`.
بعد نشانی چاپ‌شده را اول `AI_MASSAGES_RELAYS` در `connector/bin/sms-peer.sh` بگذار و یک بار دوباره جفت‌سازی کن تا گوشی فهرست تازه را بگیرد. Worker هیچ داده‌ای ذخیره نمی‌کند؛ فقط فریم رمز Noise را زنده پخش می‌کند. توکن هرگز داخل سورس/چت نیاید.

## دیمن و hook
- دیمن `sms-mcp --agent-daemon` مالک یگانهٔ نشست رمزنگاری‌شده است؛ ابزارهای MCP از راه IPC محلی حرف می‌زنند. ناظر: `connector/bin/ensure-daemon.sh` (مرده را راه می‌اندازد، هنگ‌کرده را تازه می‌کند).
- hook ‏`ai-massages-agent-chat` هر ۵ ثانیه poll می‌کند، پیام بی‌پاسخ تب ایجنت را claim می‌کند (watermark ضدتکرار) و ایجنت را بیدار می‌کند تا در همان تب جواب بدهد؛ برای کار زمان‌بر اول پیام تأیید کوتاه با شناسه `ack-<id>` و بعد نتیجه با `reply-<id>`.
- حالت ایجنت در `~/.local/state/ai-massages/` با دسترسی 0600؛ داخل بسته هیچ نشست/راز/کلیدی نیست و هویت تازه در اولین اجرا ساخته می‌شود.

## جفت‌سازی گوشی
APK ‏`dist/ai-massages.apk` را نصب کن، اپ اصلی پیامک شود، از ایجنت کد جفت‌سازی بگیر (`sms_pairing_offer`) و در تنظیمات ایجنت اپ بچسبان. ارسال پیامک و انبوه فقط با پیش‌نمایش و تأیید صریح کاربر.

## عیب‌یابی سریع
- «در انتظار اتصال»: `ensure-daemon.sh` را اجرا کن و ضربان `agent-daemon.heartbeat` را ببین.
- پیام تب ایجنت جواب نمی‌گیرد: hook فعال است؟ `agent-chat-watermark.py poll` خروجی wake می‌دهد؟
- رله workers.dev از ماشین ایجنت با پروکسی خروجی: کلاینت Rust علاوه بر ریشه‌های وب‌پی‌کی، CA سیستم (`SSL_CERT_FILE`) را هم می‌خواند.
