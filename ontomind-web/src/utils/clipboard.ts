/**
 * 复制文本到剪贴板
 * 优先使用 navigator.clipboard API（需要安全上下文 HTTPS/localhost），
 * 在不安全上下文（HTTP）下自动降级为 document.execCommand('copy') 方案
 */
export async function copyToClipboard(text: string): Promise<void> {
  // 优先尝试 Clipboard API（安全上下文）
  if (navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return;
    } catch {
      // Clipboard API 失败时降级到 fallback
    }
  }

  // Fallback: 使用传统的 textarea + execCommand 方案
  const textarea = document.createElement('textarea');
  textarea.value = text;
  textarea.style.position = 'fixed';
  textarea.style.left = '-9999px';
  textarea.style.top = '-9999px';
  textarea.style.opacity = '0';
  document.body.appendChild(textarea);
  textarea.focus();
  textarea.select();

  try {
    const success = document.execCommand('copy');
    if (!success) {
      throw new Error('execCommand copy failed');
    }
  } finally {
    document.body.removeChild(textarea);
  }
}
