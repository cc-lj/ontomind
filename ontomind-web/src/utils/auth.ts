const TOKEN_KEY = 'ontomind_token';
const USERNAME_KEY = 'ontomind_username';
const ROLE_KEY = 'ontomind_role';

export const getToken = (): string | null => localStorage.getItem(TOKEN_KEY);
export const setToken = (token: string) => localStorage.setItem(TOKEN_KEY, token);
export const removeToken = () => {
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(USERNAME_KEY);
  localStorage.removeItem(ROLE_KEY);
};
export const isAuthenticated = (): boolean => !!getToken();
export const getUsername = (): string | null => localStorage.getItem(USERNAME_KEY);
export const setUsername = (username: string) => localStorage.setItem(USERNAME_KEY, username);
export const getRole = (): string | null => localStorage.getItem(ROLE_KEY);
export const setRole = (role: string) => localStorage.setItem(ROLE_KEY, role);
export const isAdmin = (): boolean => getRole()?.toLowerCase() === 'admin';
