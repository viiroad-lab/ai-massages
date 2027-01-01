//! پروتکل Ai Massages بین گوشی و ایجنت.
//!
//! قاب پیام: JSON روی کانال رمزنگاری‌شده سرتاسری. لایه انتقال (peer) جدا از
//! این تعریف‌هاست تا با هر مسیر کشف/اتصال کار کند. احراز هویت دوطرفه با
//! جفت کلید جفت‌سازی (QR) انجام می‌شود و هیچ سرور واسطی متن پیام را نمی‌بیند.

/// نسخه پروتکل؛ در دست‌دهی اول ردوبدل می‌شود.
pub const PROTOCOL_VERSION: u32 = 1;

/// جهت پیام در گفتگو.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Direction {
    Incoming,
    Outgoing,
}

/// یک پیامک/ام‌ام‌اس برای ایجنت.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SmsMessage {
    pub id: String,
    pub thread_id: String,
    pub sim: i32,
    pub address: String,
    pub body: String,
    pub timestamp_ms: i64,
    pub direction: Direction,
    pub read: bool,
    pub is_mms: bool,
}

/// تنظیمات محدودسازی ایجنت؛ هم داخل اپ و هم از راه MCP قابل تغییر است.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AgentLimits {
    /// ایجنت اجازه خواندن پیامک دارد.
    pub can_read: bool,
    /// ایجنت اجازه ارسال پیامک دارد.
    pub can_send: bool,
    /// ارسال انبوه اجازه دارد (همیشه با پیش‌نمایش و تأیید کاربر).
    pub can_bulk_send: bool,
    /// شماره‌هایی که ایجنت نباید ببیند (مثلاً بانکی).
    pub hidden_addresses: Vec<String>,
    /// سقف خواندن در هر درخواست.
    pub max_read_batch: usize,
}

impl Default for AgentLimits {
    fn default() -> Self {
        // تصمیم کیوان: همه‌چیز در دسترس ایجنت، محدودسازی اختیاری و در تنظیمات.
        Self {
            can_read: true,
            can_send: true,
            can_bulk_send: true,
            hidden_addresses: Vec::new(),
            max_read_batch: 200,
        }
    }
}

impl AgentLimits {
    pub fn visible(&self, address: &str) -> bool {
        self.can_read && !self.hidden_addresses.iter().any(|a| a == address)
    }
}

/// درخواست‌های ایجنت به گوشی.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AgentRequest {
    ListThreads { limit: usize },
    ReadThread { thread_id: String, limit: usize },
    Search { query: String, limit: usize },
    SendSms { sim: i32, to: String, text: String },
    BulkSend { sim: i32, recipients: Vec<String>, text: String },
    QueueStatus,
    DeviceStatus,
    GetLimits,
    SetLimits(AgentLimits),
}

/// پاسخ‌های گوشی به ایجنت.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PhoneResponse {
    Messages(Vec<SmsMessage>),
    Queued { ids: Vec<u64> },
    Status { sims: Vec<SimStatus>, pending: usize },
    Limits(AgentLimits),
    /// بازخورد لازم به کاربر (مثلاً سه توقف پیاپی صف).
    UserFeedback { message_fa: String },
    Error { code: &'static str, message_fa: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SimStatus {
    pub sim: i32,
    pub carrier: String,
    pub number: Option<String>,
    pub ready: bool,
}
