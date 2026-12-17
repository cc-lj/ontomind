/**
 * 剪贴板 API 全局补丁
 *
 * 在不安全上下文（HTTP）下，navigator.clipboard.writeText 会被浏览器禁用。
 * 此文件在应用入口处导入，全局替换 writeText 方法，
 * 在不安全上下文下自动降级为 document.execCommand('copy') 方案。
 *
 * 作用范围：所有使用 navigator.clipboard.writeText 的代码，
 * 包括 Ant Design Text.copyable、第三方库等。
 */

// 仅在浏览器环境下执行
if (typeof window !== 'undefined' && typeof navigator !== 'undefined') {
  // 检查是否需要补丁：不安全上下文 或 clipboard API 不可用
  const needsPolyfill = !window.isSecureContext || !navigator.clipboard;

  if (needsPolyfill) {
    const originalWriteText = navigator.clipboard?.writeText?.bind(navigator.clipboard);

    // 创建带 fallback 的 writeText
    const patchedWriteText = async (text: string): Promise<void> => {
      // 如果在安全上下文且原生 API 可用，优先使用原生
      if (window.isSecureContext && originalWriteText) {
        try {
          await originalWriteText(text);
          return;
        } catch {
          // 原生失败，降级到 fallback
        }
      }

      // Fallback: textarea + execCommand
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
    };

    // 安全地替换 writeText
    if (navigator.clipboard) {
      Object.defineProperty(navigator.clipboard, 'writeText', {
        value: patchedWriteText,
        writable: true,
        configurable: true,
      });
    } else {
      // clipboard 对象完全不存在，创建一个
      Object.defineProperty(navigator, 'clipboard', {
        value: { writeText: patchedWriteText },
        writable: true,
        configurable: true,
      });
    }
  }
}
