/**
 * ontomind-git — Notebook 全局 Git 同步 JupyterLab 扩展
 *
 * 在 Launcher 添加「Git 同步」项，打开全局 Git 面板：
 *   - 仓库根 = 当前用户工作区（JUPYTER_SERVER_ROOT）
 *   - 文件树跟随左侧文件浏览器的当前目录，只显示当前 Notebook 工程文件夹下的文件，
 *     支持勾选后选择性 push / pull
 * 后端为 ontomind_git jupyter-server 扩展（同源 /ontomind-git/*）。
 */
import { JupyterFrontEndPlugin } from '@jupyterlab/application';
import '../style/index.css';
declare const plugin: JupyterFrontEndPlugin<void>;
export default plugin;
