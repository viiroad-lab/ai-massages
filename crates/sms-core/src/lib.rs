//! هسته مشترک اپ Ai Massages و سرور MCP.
//!
//! سیاست صف ارسال امن برای سیم‌کارت ایران (تصمیم کیوان):
//! فاصله پیش‌فرض ۸ ثانیه، سقف ۳۰ پیام در ساعت و ۲۰۰ پیام در روز برای هر سیم؛
//! توقف خودکار هنگام خطای اپراتور، شروع دوباره پس از cooldown و
//! پس از سه توقف پیاپی، بازخورد به کاربر از راه ایجنت.

pub mod protocol;
pub mod queue;

pub use queue::{
    estimate_last_release_secs, DryRunBatch, DryRunStatus, QueuePolicy, QueueStatus, SendQueue,
    SimId, StopReason,
};
