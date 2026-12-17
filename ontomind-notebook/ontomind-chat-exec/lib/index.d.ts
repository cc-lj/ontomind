/**
 * ontomind-chat-exec — JupyterLab Chat 代码执行扩展
 *
 * 监听 Chat 面板中的代码块，注入「运行」按钮，
 * 通过当前 Notebook Kernel 执行代码并展示输出。
 */
import { JupyterFrontEndPlugin } from '@jupyterlab/application';
import '../style/index.css';
declare const plugin: JupyterFrontEndPlugin<void>;
export default plugin;
