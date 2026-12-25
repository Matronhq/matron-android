package chat.matron.android.events

/// Namespace for the Matron-specific event/content-key constants. Each constant
/// matches the wire-format string the bridge / bots emit. Use the constants (not
/// string literals) at call sites so a future rename catches every reference.
object MatronEventType {
    /// Content key of the Matron X buttons protocol (a content key, not an
    /// event `type` string): a buttons prompt is an ordinary message carrying
    /// it in its content, as `{ mode, prompt, buttons: [{id, label, value}] }`.
    const val BUTTONS = "chat.matron.buttons"
}
