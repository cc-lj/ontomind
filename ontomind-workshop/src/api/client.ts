import axios from 'axios';
import { getToken, removeToken } from '@workshop/utils/auth';

const client = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1',
  timeout: 21600000,
  headers: { 'Content-Type': 'application/json' },
  maxContentLength: Infinity,
  maxBodyLength: Infinity,
});

client.interceptors.request.use((config) => {
  const token = getToken();
  if (token) config.headers.Authorization = `Bearer ${token}`;
  if (config.data instanceof FormData) {
    config.headers.delete('Content-Type');
  }
  return config;
});

client.interceptors.response.use(
  (response) => response.data,
  (error) => {
    if (error.response?.status === 401) {
      removeToken();
      window.location.href = '/ontomind/login';
      return Promise.reject(error);
    }
    let errorMessage = '请求失败';
    const backendError = error.response?.data;
    if (backendError) {
      if (backendError.message) errorMessage = backendError.message;
      else if (backendError.detail) errorMessage = backendError.detail;
      else if (typeof backendError === 'string') errorMessage = backendError;
    } else if (error.message) {
      errorMessage = error.message;
    }
    if (!error.response) {
      errorMessage = '网络连接失败，请检查网络设置';
    }
    console.error(errorMessage);
    return Promise.reject(error);
  }
);

export default client;
