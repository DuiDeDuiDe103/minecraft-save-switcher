package com.mcswitcher;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@SpringBootApplication
public class McSaveSwitcherApplication {

    private static final int DEFAULT_PORT = 18965;
    private static volatile boolean noBrowser;
    private static volatile boolean noTray;
    private volatile int activePort = DEFAULT_PORT;

    public static void main(String[] args) {
        List<String> argList = Arrays.asList(args);
        noBrowser = argList.contains("--no-browser");
        noTray = argList.contains("--no-tray");

        if (isExistingInstanceAlive(DEFAULT_PORT)) {
            if (!noBrowser) {
                openBrowser("http://127.0.0.1:" + DEFAULT_PORT);
            }
            return;
        }

        int chosenPort = chooseAvailablePort(DEFAULT_PORT);
        List<String> effectiveArgs = new ArrayList<>(argList);
        if (chosenPort != DEFAULT_PORT) {
            effectiveArgs.add("--server.port=" + chosenPort);
        }

        new SpringApplicationBuilder(McSaveSwitcherApplication.class)
                .headless(false)
                .run(effectiveArgs.toArray(String[]::new));
    }

    @EventListener
    public void onServerReady(WebServerInitializedEvent event) {
        this.activePort = event.getWebServer().getPort();
        String url = "http://127.0.0.1:" + activePort;

        if (!noTray) {
            initSystemTray(url);
        }
        if (!noBrowser) {
            openBrowser(url);
        }
    }

    private static boolean isExistingInstanceAlive(int port) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(500))
                    .build();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                    .timeout(Duration.ofMillis(800))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200 && resp.body().contains("mc-save-switcher");
        } catch (Exception e) {
            return false;
        }
    }

    private static int chooseAvailablePort(int preferred) {
        try (ServerSocket ss = new ServerSocket(preferred, 1, InetAddress.getByName("127.0.0.1"))) {
            ss.setReuseAddress(true);
            return preferred;
        } catch (IOException ignored) {
        }
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        } catch (IOException e) {
            return preferred;
        }
    }

    private static void initSystemTray(String url) {
        try {
            if (!SystemTray.isSupported()) {
                return;
            }
            SystemTray tray = SystemTray.getSystemTray();
            Image image = createGrassBlockIcon();

            PopupMenu menu = new PopupMenu();
            MenuItem openItem = new MenuItem("打开操作界面");
            openItem.addActionListener(e -> openBrowser(url));
            MenuItem exitItem = new MenuItem("退出程序");
            exitItem.addActionListener(e -> System.exit(0));
            menu.add(openItem);
            menu.addSeparator();
            menu.add(exitItem);

            TrayIcon trayIcon = new TrayIcon(image, "MC 存档背包同步器 (" + url + ")", menu);
            trayIcon.setImageAutoSize(true);
            trayIcon.addActionListener(e -> openBrowser(url));
            tray.add(trayIcon);
        } catch (Throwable ignored) {
        }
    }

    private static Image createGrassBlockIcon() {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        // Dirt body
        g.setColor(new Color(121, 85, 58));
        g.fillRect(1, 5, 14, 10);
        // Darker dirt pixels
        g.setColor(new Color(92, 62, 41));
        g.fillRect(3, 8, 2, 2);
        g.fillRect(9, 10, 3, 2);
        g.fillRect(6, 12, 2, 2);
        // Grass top
        g.setColor(new Color(93, 174, 59));
        g.fillRect(1, 1, 14, 5);
        g.fillRect(2, 6, 3, 2);
        g.fillRect(7, 6, 2, 1);
        g.fillRect(11, 6, 3, 2);
        // Highlight edge
        g.setColor(new Color(133, 212, 85));
        g.fillRect(1, 1, 14, 2);
        // Border
        g.setColor(new Color(30, 35, 30));
        g.drawRect(0, 0, 15, 15);
        g.dispose();
        return img;
    }

    private static void openBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
        } catch (IOException ignored) {
        }
    }
}
