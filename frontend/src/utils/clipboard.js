/**
 * 兼容内网 HTTP（非安全上下文）与 HTTPS 环境的统一剪贴板复制工具。
 * 优先使用现代 Clipboard API；在非安全上下文或权限受限时自动降级为
 * 临时 textarea + document.execCommand('copy')，避免静默失败。
 */
export async function copyTextSafe(text) {
  const value = text === null || text === undefined ? '' : String(text);
  if (!value) return false;
  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(value);
      return true;
    } catch {
      // 非安全上下文或失焦时降级继续尝试
    }
  }
  if (typeof document === 'undefined' || !document.body) return false;
  const alertDialogs = document.querySelectorAll('[role="alertdialog"]');
  const dialogs = document.querySelectorAll('[role="dialog"]');
  const container =
    (alertDialogs.length ? alertDialogs[alertDialogs.length - 1] : null) ||
    (dialogs.length ? dialogs[dialogs.length - 1] : null) ||
    document.body;
  const prevActive = document.activeElement;
  const textarea = document.createElement('textarea');
  textarea.value = value;
  textarea.setAttribute('readonly', '');
  textarea.style.position = 'fixed';
  textarea.style.top = '0';
  textarea.style.left = '0';
  textarea.style.width = '1px';
  textarea.style.height = '1px';
  textarea.style.opacity = '0';
  textarea.style.pointerEvents = 'none';
  try {
    container.appendChild(textarea);
    try {
      textarea.focus({ preventScroll: true });
    } catch {
      textarea.focus();
    }
    textarea.select();
    const ok = document.execCommand('copy');
    return Boolean(ok);
  } catch {
    return false;
  } finally {
    if (textarea.parentNode) {
      textarea.parentNode.removeChild(textarea);
    }
    if (
      prevActive &&
      prevActive !== textarea &&
      typeof prevActive.focus === 'function' &&
      document.contains(prevActive)
    ) {
      try {
        prevActive.focus({ preventScroll: true });
      } catch {
        try {
          prevActive.focus();
        } catch {
          // ignore focus restore failure
        }
      }
    }
  }
}
