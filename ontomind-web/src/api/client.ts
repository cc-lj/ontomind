import axios, { AxiosInstance, AxiosRequestConfig } from 'axios';
import { getToken, removeToken } from '@/utils/auth';
import { message } from 'antd';

const instance: AxiosInstance = axios.create({
  // 生产环境使用相对路径通过nginx代理，开发环境代理到后端
  baseURL: import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1',
  timeout: 21600000, // 6小时，AI自动映射等长任务需要更长超时
  headers: { 'Content-Type': 'application/json' },
  maxContentLength: Infinity,
  maxBodyLength: Infinity,
});

// 请求拦截器：注入 JWT
instance.interceptors.request.use((config) => {
  const token = getToken();
  if (token) config.headers.Authorization = `Bearer ${token}`;
  // 如果请求体是 FormData，删除默认的 Content-Type，让浏览器自动设置（含 boundary）
  if (config.data instanceof FormData) {
    config.headers.delete('Content-Type');
  }
  return config;
});

// 响应拦截器：统一错误处理
instance.interceptors.response.use(
  (response) => response.data,
  (error) => {
    // 用户主动取消（AbortController 触发）：不弹全局错误 toast，交由调用方处理
    if (axios.isCancel(error)) {
      error.message = '已取消';
      return Promise.reject(error);
    }
    if (error.response?.status === 401) {
      removeToken();
      window.location.href = '/ontomind/login';
      message.error('登录已过期，请重新登录');
      return Promise.reject(error);
    }

    // 提取错误消息
    let errorMessage = '请求失败';
    const backendError = error.response?.data;

    if (error.response) {
      // 服务端已返回 HTTP 响应：优先取后端 message，其次带出状态码，便于定位
      const status = error.response.status;
      if (backendError?.message) {
        errorMessage = backendError.message;
      } else if (backendError?.detail) {
        // 兼容 FastAPI 等返回的 detail 字段
        errorMessage = backendError.detail;
      } else if (typeof backendError === 'string') {
        errorMessage = backendError;
      } else if (status >= 500) {
        errorMessage = `服务端异常（HTTP ${status}），请稍后重试或联系管理员`;
      } else {
        errorMessage = `请求失败（HTTP ${status}）`;
      }
    } else {
      // 未收到 HTTP 响应 = 网络层失败，区分超时 / 断网 / 连接中断，给出具体原因
      if (error.code === 'ECONNABORTED' || /timeout/i.test(error.message || '')) {
        errorMessage = '请求超时，服务处理耗时过长，请稍后重试';
      } else if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        errorMessage = '网络已断开，请检查网络连接';
      } else {
        errorMessage = '网络连接中断，请检查网络或稍后重试';
      }
    }

    // 将具体原因写回 error.message，使各调用方的 error.message 拿到可读文案而非 axios 通用 "Network Error"
    error.message = errorMessage;

    // 心跳等后台静默请求（config.skipErrorToast=true）不弹全局错误，避免每 2 分钟刷 toast
    if (!(error.config as any)?.skipErrorToast) {
      message.error(errorMessage);
    }
    return Promise.reject(error);
  }
);

/**
 * 类型化客户端：响应拦截器已 `return response.data` 解包，
 * 故各方法对外直接返回解包后的数据类型 `T`（而非 AxiosResponse<T>），
 * 与运行时行为一致，调用方 `const res = await client.get<ApiResponse<X>>()` 后 `res.data` 即 `X`。
 */
interface HttpClient {
  get<T = any>(url: string, config?: AxiosRequestConfig): Promise<T>;
  delete<T = any>(url: string, config?: AxiosRequestConfig): Promise<T>;
  post<T = any>(url: string, data?: any, config?: AxiosRequestConfig): Promise<T>;
  put<T = any>(url: string, data?: any, config?: AxiosRequestConfig): Promise<T>;
}

const client = instance as unknown as HttpClient;

export default client;
