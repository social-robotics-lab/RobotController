package main;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;
import org.json.JSONObject;
import static main.ApplicationTestSupport.*;

final class ActionTcpTestSupport {
    static final String PLAY = "play_action_v2";
    static final String CANCEL = "cancel_action_v2";
    static final String NIL = "00000000-0000-0000-0000-000000000000";
    static final String POSE = "{\"ServoTracks\":{\"BODY_Y\":[{\"Msec\":200,\"Value\":3}]}}";

    private ActionTcpTestSupport() { }

    static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    static String cancelBody(String id) { return new JSONObject().put("ActionId", id).toString(); }

    static JSONObject exchange(Checks check, Fixture fixture, String command, String body) throws Exception {
        return exchange(check, fixture, command, utf8(body));
    }

    static JSONObject exchange(Checks check, Fixture fixture, String command, byte[] body) throws Exception {
        try (Client client = fixture.listener.connect()) {
            client.frame(utf8(command));
            client.frame(body);
            return readAck(check, client);
        }
    }

    static JSONObject readAck(Checks check, Client client) throws IOException {
        JSONObject reply = new JSONObject(new String(client.response(), StandardCharsets.UTF_8));
        client.eof(check);
        return reply;
    }

    static UUID success(Checks check, JSONObject reply, String status) {
        check.eq(new HashSet<>(Arrays.asList("Status", "ActionId")), reply.keySet());
        check.eq(status, reply.getString("Status"));
        String value = reply.getString("ActionId");
        UUID id = UUID.fromString(value);
        check.eq(id.toString(), value);
        return id;
    }

    static void failure(Checks check, JSONObject reply, String code) {
        check.eq(new HashSet<>(Arrays.asList("Status", "Code", "Message")), reply.keySet());
        check.eq("error", reply.getString("Status"));
        check.eq(code, reply.getString("Code"));
        String detail = reply.getString("Message");
        check.yes(!detail.isEmpty() && detail.length() <= 100);
    }

    static byte[] frames(byte[]... bodies) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            for (byte[] body : bodies) {
                out.writeInt(body.length);
                out.write(body);
            }
        }
        return bytes.toByteArray();
    }

    static byte[] request(String command, String body) throws IOException {
        return frames(utf8(command), utf8(body));
    }

    static JSONObject memoryAck(Checks check, byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int size = in.readInt();
            check.yes(size > 0 && size <= 4096);
            byte[] body = new byte[size];
            in.readFully(body);
            check.eq(-1, in.read());
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        }
    }

    static final class MemorySocket extends Socket {
        private final InputStream input;
        private final OutputStream output;
        final ByteArrayOutputStream captured;

        MemorySocket(byte[] request) {
            this(request, new ByteArrayOutputStream());
        }

        MemorySocket(byte[] request, OutputStream output) {
            this.input = new ByteArrayInputStream(request);
            this.output = output;
            captured = output instanceof ByteArrayOutputStream ? (ByteArrayOutputStream) output : null;
        }

        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() { return output; }
    }
}
