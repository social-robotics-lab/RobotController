package main;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

public class Params {
    private static final Settings DEFAULT = Settings.load(Paths.get("System.properties"));
    public static final String robotType = DEFAULT.robotType;
    public static final int port = DEFAULT.port;

    static final class Settings {
        final String robotType;
        final int port;

        private Settings(String robotType, int port) {
            this.robotType = robotType;
            this.port = port;
        }

        static Settings load(Path path) {
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(path)) {
                properties.load(input);
            } catch (IOException | IllegalArgumentException ex) {
                throw new IllegalArgumentException("Could not read configuration: " + path, ex);
            }
            String robotType = required(properties, "ROBOT_TYPE");
            ApplicationRuntime.robotType(robotType);
            String textPort = required(properties, "PORT");
            int port;
            try {
                port = Integer.parseInt(textPort);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("PORT must be an integer", ex);
            }
            if (port < 0 || port > 65535) throw new IllegalArgumentException("PORT is outside the TCP port range");
            return new Settings(robotType, port);
        }

        private static String required(Properties properties, String name) {
            String value = properties.getProperty(name);
            if (value == null) throw new IllegalArgumentException("Missing configuration key: " + name);
            return value;
        }
    }
}
