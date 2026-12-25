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
  if (typeof document === 'undefined') return false;
  try {
    const textarea = document.createElement('textarea');
    textarea.value = value;
    textarea.setAttribute('readonly', '');
    textarea.style.position = 'fixed';
    textarea.style.top = '-9999px';
    textarea.style.left = '-9999px';
    document.body.appendChild(textarea);
    textarea.focus();
    textarea.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(textarea);
    return Boolean(ok);
  } catch {
    return false;
  }
}
