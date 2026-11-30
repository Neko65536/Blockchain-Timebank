// api/request.js
import axios from 'axios';
import router from '@/router';
import store from '@/store';
import { removeToken, getToken } from './auth';

const resolveBaseURL = () => {
  const configured = process.env.VUE_APP_API_BASE_URL;
  if (configured) {
    return configured.replace(/\/$/, '');
  }
  return process.env.NODE_ENV === 'development' ? 'http://localhost:8080' : '/api';
};

// 创建 axios 实例
const request = axios.create({
  baseURL: resolveBaseURL(), // 设置基础 URL
  timeout: 5000 // 设置超时时间
});

// 请求拦截器
request.interceptors.request.use(
  config => {
    // 这里可以根据需要添加一些逻辑，比如添加 token 等
    const token = getToken();
    if (token) {
      //config.headers['Authorization'] = `Bearer ${token}`;
      config.headers.token = token; // 将token存储在请求头的token字段中
    }
    return config;
  },
  error => {
    // 对请求错误做些什么
    return Promise.reject(error);
  }
);

// 响应拦截器
request.interceptors.response.use(
  response => response.data,
  error => {
    const status = error.response && error.response.status;
    if (status === 401) {
      // 未登录 / token 失效 / 令牌已撤销
      removeToken();
      store.commit('removeToken');
      if (router.currentRoute.path !== '/') router.push('/');
    } else if (status === 403) {
      // 无权限或强制改密：给出明确提示，不强制登出
      const msg = error.response.data && error.response.data.msg;
      alert(msg === 'MUST_CHANGE_PASSWORD' ? '请先修改初始密码' : '没有访问权限');
    }
    return Promise.reject(error);
  }
);

export default request;
