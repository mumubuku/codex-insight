package local.insight;

import java.awt.*;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.JOptionPane;

/** All entry points are safe to call outside the AWT event dispatch thread. */
final class TrayDesktop implements TrayService.Notifier {
    private TrayIcon icon;
    private MenuItem toggle,summary;
    private String lastLabel;

    private static BufferedImage image(int pixels) {
        // Match the same logo as frontend/public/mark.svg, including on high-DPI displays.
        BufferedImage bitmap=new BufferedImage(pixels,pixels,BufferedImage.TYPE_INT_ARGB);
        Graphics2D g=bitmap.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.scale(pixels/40d,pixels/40d);
            g.setPaint(new GradientPaint(0,0,new Color(0x866aff),40,40,new Color(0x5138da)));
            g.fillRoundRect(0,0,40,40,22,22);
            g.setColor(Color.WHITE);
            g.setStroke(new BasicStroke(3.3f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
            Path2D path=new Path2D.Double();
            path.moveTo(10.5,14.5);path.lineTo(16,20);path.lineTo(10.5,25.5);
            g.draw(path);
            g.drawLine(20,26,20,16);
            g.drawLine(25,26,25,11);
            g.drawLine(30,26,30,19);
        } finally { g.dispose(); }
        return bitmap;
    }

    private static MenuItem item(PopupMenu menu,String title,Runnable action) {
        MenuItem entry=new MenuItem(title);
        entry.addActionListener(e->action.run());
        menu.add(entry);
        return entry;
    }

    @Override public void install(int port,Runnable onToggle,Runnable onTest,Runnable onExit) throws Exception {
        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) throw new UnsupportedOperationException();
        URI url=URI.create("http://127.0.0.1:"+port+"/");
        EventQueue.invokeAndWait(()->{
            SystemTray tray=SystemTray.getSystemTray();
            PopupMenu menu=new PopupMenu();
            Font font=new Font("Microsoft YaHei UI",Font.PLAIN,13);
            if (font.canDisplayUpTo("打开工作台暂停通知退出")<0) menu.setFont(font);
            summary=new MenuItem("Codex Insight");
            summary.setEnabled(false);
            menu.add(summary);
            menu.addSeparator();
            item(menu,"打开工作台",()->open(url));
            toggle=item(menu,"开启后台提醒",onToggle);
            item(menu,"发送测试通知",onTest);
            menu.addSeparator();
            item(menu,"退出 Codex Insight",onExit);
            int pixels=Math.max(16,tray.getTrayIconSize().height);
            TrayIcon entry=new TrayIcon(image(pixels),"Codex Insight",menu);
            entry.setImageAutoSize(true);
            entry.addActionListener(e->open(url));
            try {
                tray.add(entry);
                icon=entry;
            } catch (AWTException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void open(URI url) {
        try {
            Desktop.getDesktop().browse(url);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(null,"请在浏览器打开 "+url,"Codex Insight",JOptionPane.INFORMATION_MESSAGE);
        }
    }

    @Override public void update(boolean enabled,boolean paused,int pending) {
        String label=!enabled?"后台提醒已关闭":paused?"后台提醒已暂停":"待核对 "+pending+" 项";
        String text=!enabled?"开启后台提醒":paused?"恢复后台提醒":"暂停后台提醒";
        EventQueue.invokeLater(()->{
            if (icon==null || label.equals(lastLabel)) return;
            lastLabel=label;
            icon.setToolTip("Codex Insight · "+label);
            summary.setLabel(label);
            toggle.setLabel(text);
        });
    }

    @Override public void show(int added) {
        EventQueue.invokeLater(()->{
            if (icon==null) return;
            String body=added==0?"测试通知。关闭浏览器后，托盘仍可继续运行。":
                    "新增 "+added+" 个会话提醒。请打开工作台核对。";
            icon.displayMessage("Codex Insight",body,TrayIcon.MessageType.INFO);
        });
    }

    @Override public void close() {
        Runnable remove=()->{
            if (icon!=null) {
                SystemTray.getSystemTray().remove(icon);
                icon=null;
            }
        };
        if (EventQueue.isDispatchThread()) {
            remove.run();
            return;
        }
        // Give the OS time to remove the icon while the shutdown hook is still running.
        CountDownLatch finished=new CountDownLatch(1);
        EventQueue.invokeLater(()->{
            try { remove.run(); }
            finally { finished.countDown(); }
        });
        try { finished.await(1,TimeUnit.SECONDS); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }
}
