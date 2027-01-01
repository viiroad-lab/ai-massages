//! صف ارسال امن پیامک.
//!
//! همه زمان‌ها ثانیه یونیکس‌اند تا هسته بدون وابستگی و روی گوشی و سرور یکسان کار کند.

use std::collections::VecDeque;

/// شناسه سیم‌کارت (subscriptionId اندروید).
pub type SimId = i32;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QueuePolicy {
    /// فاصله حداقلی بین دو ارسال روی یک سیم (ثانیه).
    pub min_interval_secs: i64,
    /// سقف ارسال در یک ساعت لغزان، هر سیم.
    pub max_per_hour: usize,
    /// سقف ارسال در یک روز لغزان، هر سیم.
    pub max_per_day: usize,
    /// مدت توقف پس از خطای اپراتور، پیش از شروع دوباره خودکار (ثانیه).
    pub cooldown_secs: i64,
    /// پس از این تعداد توقف پیاپی، بازخورد به کاربر فرستاده می‌شود.
    pub max_consecutive_stops: u32,
}

impl Default for QueuePolicy {
    fn default() -> Self {
        Self {
            min_interval_secs: 8,
            max_per_hour: 30,
            max_per_day: 200,
            cooldown_secs: 15 * 60,
            max_consecutive_stops: 3,
        }
    }
}

/// دلیل توقف صف؛ از نتیجه‌های SmsManager اندروید نگاشت می‌شود.
/// نبود اعتبار کد مشخصی ندارد و معمولاً GENERIC_FAILURE می‌آید.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StopReason {
    /// خطای عمومی اپراتور (احتمال نبود اعتبار یا مسدودی موقت).
    GenericFailure,
    /// سرویس رادیویی در دسترس نیست (آنتن/حالت پرواز).
    NoService,
    /// رادیو خاموش است.
    RadioOff,
    /// PDU نامعتبر؛ خطای برنامه، تکرارش بی‌فایده است.
    NullPdu,
    /// سقف ارسال اندروید/اپراتور رد شد.
    LimitExceeded,
}

impl StopReason {
    /// پیام فارسی برای بازخورد به کاربر از راه ایجنت.
    pub fn user_message_fa(&self) -> &'static str {
        match self {
            StopReason::GenericFailure => {
                "ارسال پیامک سه بار پیاپی متوقف شد؛ احتمالاً سیم‌کارت اعتبار ندارد یا اپراتور ارسال را موقتاً محدود کرده است. اعتبار سیم‌کارت را بررسی کن."
            }
            StopReason::NoService => {
                "ارسال پیامک سه بار پیاپی متوقف شد؛ سرویس شبکه در دسترس نیست. آنتن و حالت پرواز گوشی را بررسی کن."
            }
            StopReason::RadioOff => {
                "ارسال پیامک سه بار پیاپی متوقف شد؛ رادیوی گوشی خاموش است."
            }
            StopReason::NullPdu => {
                "ارسال پیامک به دلیل خطای داخلی قالب پیام متوقف شد؛ پیام در صف ماند تا بررسی شود."
            }
            StopReason::LimitExceeded => {
                "ارسال پیامک سه بار پیاپی به سقف مجاز اپراتور/اندروید خورد و متوقف شد؛ صف پس از استراحت طولانی‌تر ادامه می‌یابد."
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueuedSms {
    pub id: u64,
    pub sim: SimId,
    pub to: String,
    pub text: String,
    /// دسته ارسال انبوه؛ برای پیش‌نمایش و تأیید کاربر.
    pub batch: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum QueueEvent {
    /// پیام برای ارسال آزاد شد.
    Released(QueuedSms),
    /// صف تا زمان مشخص در cooldown است.
    CoolingDown { until: i64, reason: StopReason },
    /// سه توقف پیاپی: بازخورد به کاربر از راه ایجنت لازم است.
    NeedsUserFeedback { reason: StopReason, message_fa: &'static str },
    /// سقف ساعت/روز پر شده؛ زودترین زمان آزادشدن بعدی.
    RateLimited { next_at: i64 },
    /// کاربر/ایجنت صف را دستی متوقف کرده است؛ تا ادامه هیچ ارسالی نیست.
    Paused,
    /// صف خالی است.
    Empty,
}

/// گزارش لحظه‌ای صف برای ایجنت/رابط کاربری.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QueueStatus {
    pub pending: usize,
    pub paused: bool,
    pub consecutive_stops: u32,
    pub cooldown_until: i64,
    pub sent_last_hour: usize,
    pub sent_today: usize,
}

/// شبیه‌سازی دقیق آزادشدن `count` پیام روی یک سیم: ثانیهٔ آزادشدن
/// آخرین پیام نسبت به شروع (پیام اول در t=0). فرمول قبلی
/// max(فاصله، ساعت، روز) برای مثلاً ۶۰ پیام کم‌برآورد می‌کرد
/// (۳۶۰۰ به‌جای ۳۸۳۲) چون بعد از بازشدن سقف ساعتی، فاصلهٔ بین
/// پیام‌های بعدی هم باید شمرده شود.
pub fn estimate_last_release_secs(count: usize, policy: QueuePolicy) -> i64 {
    if count == 0 {
        return 0;
    }
    let mut sent_at: VecDeque<i64> = VecDeque::new();
    let mut t: i64 = 0;
    for i in 0..count {
        if i > 0 {
            t += policy.min_interval_secs.max(0);
            loop {
                while let Some(&old) = sent_at.front() {
                    if t - old >= 86_400 {
                        sent_at.pop_front();
                    } else {
                        break;
                    }
                }
                let in_hour = sent_at.iter().filter(|&&s| t - s < 3_600).count();
                if in_hour >= policy.max_per_hour && policy.max_per_hour > 0 {
                    let oldest_in_hour = sent_at
                        .iter()
                        .copied()
                        .filter(|&s| t - s < 3_600)
                        .min()
                        .unwrap_or(t);
                    t = oldest_in_hour + 3_600;
                    continue;
                }
                if sent_at.len() >= policy.max_per_day && policy.max_per_day > 0 {
                    t = sent_at.front().copied().unwrap_or(t) + 86_400;
                    continue;
                }
                break;
            }
        }
        sent_at.push_back(t);
    }
    t
}

/// دستهٔ ارسال انبوه خشک (dry-run): هیچ پیامکی نمی‌رود؛ پیشرفت فقط
/// از روی زمان فعال (بدون مدت توقف) و اینتروال محاسبه می‌شود تا
/// پیش‌نمایش/صف/توقف/ادامه/لغو/گزارش بدون سیم‌کارت تست شود.
/// پیام اول در لحظهٔ شروع «ارسال‌شده» حساب می‌شود، بعدی هر
/// `interval_secs` ثانیهٔ فعال.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DryRunBatch {
    pub recipients: Vec<String>,
    pub interval_secs: i64,
    pub started_at: i64,
    pub paused_total_secs: i64,
    pub paused_since: Option<i64>,
    pub cancelled_at: Option<i64>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DryRunStatus {
    pub total: usize,
    pub sent: usize,
    pub pending: usize,
    pub paused: bool,
    pub cancelled: bool,
    pub finished: bool,
    /// ثانیهٔ فعال سپری‌شده (مدت توقف‌ها از آن کم شده است).
    pub active_elapsed_secs: i64,
    /// برآورد ثانیه تا آخرین پیام از لحظهٔ گزارش؛ None یعنی تمام/لغو.
    pub eta_secs: Option<i64>,
}

impl DryRunBatch {
    pub fn new(recipients: Vec<String>, interval_secs: i64, now: i64) -> Self {
        Self {
            recipients,
            interval_secs: interval_secs.max(1),
            started_at: now,
            paused_total_secs: 0,
            paused_since: None,
            cancelled_at: None,
        }
    }

    fn active_elapsed(&self, now: i64) -> i64 {
        let end = self.cancelled_at.unwrap_or(now);
        let mut elapsed = end - self.started_at - self.paused_total_secs;
        if let Some(since) = self.paused_since {
            if self.cancelled_at.is_none() {
                elapsed -= now - since;
            }
        }
        elapsed.max(0)
    }

    pub fn status(&self, now: i64) -> DryRunStatus {
        let total = self.recipients.len();
        let elapsed = self.active_elapsed(now);
        let sent = if total == 0 {
            0
        } else {
            ((elapsed / self.interval_secs) + 1).min(total as i64) as usize
        };
        let finished = total > 0 && sent >= total;
        let eta_secs = if finished || self.cancelled_at.is_some() {
            None
        } else {
            Some(((total as i64 - 1) * self.interval_secs - elapsed).max(0))
        };
        DryRunStatus {
            total,
            sent,
            pending: total - sent,
            paused: self.paused_since.is_some() && self.cancelled_at.is_none(),
            cancelled: self.cancelled_at.is_some(),
            finished,
            active_elapsed_secs: elapsed,
            eta_secs,
        }
    }

    /// توقف دستی؛ روی دستهٔ تمام‌شده/لغوشده بی‌اثر است (false).
    pub fn pause(&mut self, now: i64) -> bool {
        if self.paused_since.is_some() || self.cancelled_at.is_some() || self.status(now).finished {
            return false;
        }
        self.paused_since = Some(now);
        true
    }

    /// ادامه پس از توقف؛ مدت توقف از زمان فعال کم می‌شود.
    pub fn resume(&mut self, now: i64) -> bool {
        match self.paused_since.take() {
            Some(since) => {
                self.paused_total_secs += (now - since).max(0);
                true
            }
            None => false,
        }
    }

    /// لغو: پیشرفت در همان لحظه یخ می‌زند و گزارش نهایی می‌ماند.
    pub fn cancel(&mut self, now: i64) -> bool {
        if self.cancelled_at.is_some() || self.status(now).finished {
            return false;
        }
        if let Some(since) = self.paused_since.take() {
            self.paused_total_secs += (now - since).max(0);
        }
        self.cancelled_at = Some(now);
        true
    }
}

#[derive(Debug, Default)]
struct SimState {
    sent_at: VecDeque<i64>,
    cooldown_until: i64,
    consecutive_stops: u32,
    last_reason: Option<StopReason>,
    feedback_sent: bool,
}

#[derive(Debug)]
pub struct SendQueue {
    policy: QueuePolicy,
    pending: VecDeque<QueuedSms>,
    sims: std::collections::HashMap<SimId, SimState>,
    next_id: u64,
    paused: bool,
}

impl SendQueue {
    pub fn new(policy: QueuePolicy) -> Self {
        Self {
            policy,
            pending: VecDeque::new(),
            sims: Default::default(),
            next_id: 1,
            paused: false,
        }
    }

    /// توقف دستی کل صف (کاربر/ایجنت)؛ با cooldown اپراتوری فرق دارد
    /// و تا `unpause` هیچ پیامی آزاد نمی‌شود.
    pub fn pause(&mut self) {
        self.paused = true;
    }

    pub fn unpause(&mut self) {
        self.paused = false;
    }

    pub fn is_paused(&self) -> bool {
        self.paused
    }

    /// لغو همهٔ پیام‌های منتظر؛ تعداد حذف‌شده برمی‌گردد.
    pub fn cancel_all(&mut self) -> usize {
        let n = self.pending.len();
        self.pending.clear();
        self.paused = false;
        n
    }

    /// لغو فقط پیام‌های یک دستهٔ انبوه.
    pub fn cancel_batch(&mut self, batch: u64) -> usize {
        let before = self.pending.len();
        self.pending.retain(|s| s.batch != Some(batch));
        before - self.pending.len()
    }

    /// گزارش صف: منتظر، توقف دستی، بدترین توقف پیاپی/cooldown سیم‌ها
    /// و ارسال ساعت/روز اخیر روی همهٔ سیم‌ها.
    pub fn status(&mut self, now: i64) -> QueueStatus {
        let mut consecutive_stops = 0;
        let mut cooldown_until = 0;
        let mut sent_last_hour = 0;
        let mut sent_today = 0;
        for state in self.sims.values_mut() {
            Self::prune(state, now);
            consecutive_stops = consecutive_stops.max(state.consecutive_stops);
            cooldown_until = cooldown_until.max(state.cooldown_until);
            sent_last_hour += state.sent_at.iter().filter(|&&t| now - t < 3_600).count();
            sent_today += state.sent_at.len();
        }
        QueueStatus {
            pending: self.pending.len(),
            paused: self.paused,
            consecutive_stops,
            cooldown_until,
            sent_last_hour,
            sent_today,
        }
    }

    pub fn policy(&self) -> QueuePolicy {
        self.policy
    }

    pub fn enqueue(&mut self, sim: SimId, to: String, text: String, batch: Option<u64>) -> u64 {
        let id = self.next_id;
        self.next_id += 1;
        self.pending.push_back(QueuedSms { id, sim, to, text, batch });
        id
    }

    pub fn pending_len(&self) -> usize {
        self.pending.len()
    }

    fn prune(state: &mut SimState, now: i64) {
        while let Some(&t) = state.sent_at.front() {
            if now - t >= 86_400 {
                state.sent_at.pop_front();
            } else {
                break;
            }
        }
    }

    /// پیام بعدی قابل ارسال را در زمان `now` برمی‌گرداند یا دلیل صبر را می‌گوید.
    /// پیام آزادشده از صف برداشته می‌شود؛ نتیجه ارسال باید با
    /// `report_sent` یا `report_failure` ثبت شود.
    pub fn poll(&mut self, now: i64) -> QueueEvent {
        if self.paused {
            return if self.pending.is_empty() {
                QueueEvent::Empty
            } else {
                QueueEvent::Paused
            };
        }
        let Some(head) = self.pending.front().cloned() else {
            return QueueEvent::Empty;
        };
        let policy = self.policy;
        let state = self.sims.entry(head.sim).or_default();
        Self::prune(state, now);

        if state.consecutive_stops >= policy.max_consecutive_stops && !state.feedback_sent {
            state.feedback_sent = true;
            let reason = state.last_reason.unwrap_or(StopReason::GenericFailure);
            return QueueEvent::NeedsUserFeedback {
                reason,
                message_fa: reason.user_message_fa(),
            };
        }
        if now < state.cooldown_until {
            return QueueEvent::CoolingDown {
                until: state.cooldown_until,
                reason: state.last_reason.unwrap_or(StopReason::GenericFailure),
            };
        }
        if let Some(&last) = state.sent_at.back() {
            let next_at = last + policy.min_interval_secs;
            if now < next_at {
                return QueueEvent::RateLimited { next_at };
            }
        }
        let in_hour = state.sent_at.iter().filter(|&&t| now - t < 3_600).count();
        if in_hour >= policy.max_per_hour {
            let oldest_in_hour = state
                .sent_at
                .iter()
                .copied()
                .filter(|&t| now - t < 3_600)
                .min()
                .unwrap_or(now);
            return QueueEvent::RateLimited { next_at: oldest_in_hour + 3_600 };
        }
        if state.sent_at.len() >= policy.max_per_day {
            let oldest = state.sent_at.front().copied().unwrap_or(now);
            return QueueEvent::RateLimited { next_at: oldest + 86_400 };
        }

        self.pending.pop_front();
        QueueEvent::Released(head)
    }

    /// ارسال موفق: شمارنده توقف‌های پیاپی صفر می‌شود.
    pub fn report_sent(&mut self, sim: SimId, now: i64) {
        let state = self.sims.entry(sim).or_default();
        state.sent_at.push_back(now);
        state.consecutive_stops = 0;
        state.feedback_sent = false;
        state.last_reason = None;
    }

    /// خطای اپراتور: پیام به ابتدای صف برمی‌گردد، صف cooldown می‌گیرد و
    /// پس از سه توقف پیاپی، `poll` رویداد بازخورد به کاربر می‌دهد.
    /// پس از cooldown صف خودش دوباره شروع می‌شود.
    pub fn report_failure(&mut self, sms: QueuedSms, reason: StopReason, now: i64) {
        let sim = sms.sim;
        self.pending.push_front(sms);
        let cooldown = self.policy.cooldown_secs;
        let state = self.sims.entry(sim).or_default();
        state.consecutive_stops += 1;
        state.last_reason = Some(reason);
        // برای خطای قالب، تلاش دوباره بی‌فایده است؛ cooldown بلندتر تا کاربر ببیند.
        let extra = if reason == StopReason::NullPdu { 4 } else { 1 };
        state.cooldown_until = now + cooldown * extra;
    }

    /// کاربر مشکل را رفع کرد (مثلاً اعتبار خرید)؛ صف فوراً ادامه می‌یابد.
    pub fn resume(&mut self, sim: SimId) {
        if let Some(state) = self.sims.get_mut(&sim) {
            state.cooldown_until = 0;
            state.consecutive_stops = 0;
            state.feedback_sent = false;
            state.last_reason = None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn released(ev: QueueEvent) -> QueuedSms {
        match ev {
            QueueEvent::Released(s) => s,
            other => panic!("انتظار Released بود، آمد: {other:?}"),
        }
    }

    #[test]
    fn interval_and_hourly_cap() {
        let mut q = SendQueue::new(QueuePolicy::default());
        for _ in 0..35 {
            q.enqueue(1, "09120000000".into(), "سلام".into(), Some(1));
        }
        let mut now = 1_000_000;
        for i in 0..30 {
            let s = released(q.poll(now));
            q.report_sent(s.sim, now);
            now += 8;
            let _ = i;
        }
        // پیام ۳۱ در همان ساعت نباید آزاد شود.
        match q.poll(now) {
            QueueEvent::RateLimited { .. } => {}
            other => panic!("سقف ساعتی اعمال نشد: {other:?}"),
        }
        // یک ساعت بعد آزاد می‌شود.
        let s = released(q.poll(now + 3_600));
        q.report_sent(s.sim, now + 3_600);
    }

    #[test]
    fn three_stops_then_feedback_and_auto_resume() {
        let mut q = SendQueue::new(QueuePolicy::default());
        q.enqueue(2, "09120000000".into(), "سلام".into(), None);
        let mut now = 2_000_000;
        for stop in 1..=3 {
            let s = released(q.poll(now));
            q.report_failure(s, StopReason::GenericFailure, now);
            if stop < 3 {
                // در cooldown است و بعد از آن خودش شروع می‌شود.
                match q.poll(now + 60) {
                    QueueEvent::CoolingDown { .. } => {}
                    other => panic!("cooldown اعمال نشد: {other:?}"),
                }
                now += 15 * 60 + 1;
            }
        }
        match q.poll(now) {
            QueueEvent::NeedsUserFeedback { message_fa, .. } => {
                assert!(message_fa.contains("اعتبار"));
            }
            other => panic!("بازخورد کاربر نیامد: {other:?}"),
        }
        // بازخورد فقط یک بار؛ بعد cooldown و سپس ادامه خودکار.
        now += 15 * 60 + 1;
        let s = released(q.poll(now));
        q.report_sent(s.sim, now);
        assert_eq!(q.pending_len(), 0);
    }

    #[test]
    fn sims_are_independent() {
        let mut q = SendQueue::new(QueuePolicy::default());
        q.enqueue(1, "09120000000".into(), "الف".into(), None);
        q.enqueue(2, "09120000000".into(), "ب".into(), None);
        let s = released(q.poll(100));
        q.report_failure(s, StopReason::NoService, 100);
        // سر صف سیم ۱ در cooldown است؛ ترتیب صف حفظ می‌شود.
        match q.poll(101) {
            QueueEvent::CoolingDown { .. } => {}
            other => panic!("{other:?}"),
        }
        q.resume(1);
        let s = released(q.poll(102));
        assert_eq!(s.sim, 1);
    }

    #[test]
    fn manual_pause_resume_cancel_and_status() {
        let mut q = SendQueue::new(QueuePolicy::default());
        q.enqueue(1, "09120000001".into(), "الف".into(), Some(7));
        q.enqueue(1, "09120000002".into(), "ب".into(), Some(7));
        q.enqueue(1, "09120000003".into(), "ج".into(), Some(8));
        q.pause();
        assert!(matches!(q.poll(1_000), QueueEvent::Paused));
        let st = q.status(1_000);
        assert_eq!((st.pending, st.paused), (3, true));
        q.unpause();
        let s = released(q.poll(1_000));
        q.report_sent(s.sim, 1_000);
        assert_eq!(q.cancel_batch(7), 1);
        assert_eq!(q.status(1_000).sent_last_hour, 1);
        assert_eq!(q.cancel_all(), 1);
        assert!(matches!(q.poll(1_001), QueueEvent::Empty));
    }

    #[test]
    fn estimate_simulates_interval_after_hourly_cap() {
        let p = QueuePolicy::default();
        assert_eq!(estimate_last_release_secs(0, p), 0);
        assert_eq!(estimate_last_release_secs(1, p), 0);
        assert_eq!(estimate_last_release_secs(30, p), 29 * 8);
        assert_eq!(estimate_last_release_secs(31, p), 3_600);
        // ۳۱مین در ۳۶۰۰ و ۲۹ پیام بعدی هر ۸ ثانیه: ۳۸۳۲ نه ۳۶۰۰.
        assert_eq!(estimate_last_release_secs(60, p), 3_832);
        let fast = QueuePolicy { min_interval_secs: 3, ..p };
        assert_eq!(estimate_last_release_secs(5, fast), 12);
    }

    #[test]
    fn dry_run_interval_pause_resume_cancel_report() {
        let numbers: Vec<String> = (1..=5).map(|i| format!("0912000000{i}")).collect();
        let mut batch = DryRunBatch::new(numbers, 8, 10_000);
        assert_eq!(batch.status(10_000).sent, 1);
        assert_eq!(batch.status(10_016).sent, 3);
        assert_eq!(batch.status(10_016).eta_secs, Some(16));
        assert!(batch.pause(10_016));
        // مدت توقف پیشرفت نمی‌سازد.
        assert_eq!(batch.status(10_616).sent, 3);
        assert!(batch.status(10_616).paused);
        assert!(batch.resume(10_616));
        assert_eq!(batch.status(10_624).sent, 4);
        let done = batch.status(10_632);
        assert!(done.finished && done.pending == 0 && done.eta_secs.is_none());
        assert!(!batch.pause(10_632));

        let mut cancelled = DryRunBatch::new(vec!["09120000001".into(), "09120000002".into(), "09120000003".into()], 5, 0);
        assert!(cancelled.cancel(5));
        let st = cancelled.status(10_000);
        assert!(st.cancelled && st.sent == 2 && st.pending == 1);
    }
}
