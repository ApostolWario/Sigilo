import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * Sigilo Relay: micro-servidor puente TCP/TLS de conocimiento cero (Java 17 puro, sin dependencias).
 * Empareja sockets salientes entre Sigilo Servidor y Sigilo Cliente sin abrir puertos en el router.
 * Todo el tráfico de archivos y autenticación sigue cifrado extremo a extremo con AES-256-GCM y HMAC.
 *
 * Variables de entorno / argumentos:
 *   RELAY_PORT o PORT (defecto: 45922) | --port <puerto>
 *   RELAY_TOKEN (opcional)             | --token <secreto>
 *   RELAY_MAX_CONNS (defecto: 256)
 *   RELAY_TLS_KEYSTORE y RELAY_TLS_PASSWORD (opcional, PKCS12 para TLS nativo)
 */
public final class SigiloRelay {

    private static final int MAX_HANDSHAKE_BYTES = 8 * 1024;
    private static final int TIMEOUT_HANDSHAKE_MS = 15_000;
    private static final int TIMEOUT_CONTROL_MS = 70_000;
    private static final long TIMEOUT_ESPERA_SERVIDOR_MS = 20_000L;
    private static final int BUFFER_PIPE = 32 * 1024;

    private final int puerto;
    private final String tokenRequerido;
    private final int maxConexiones;
    private final String keystoreRuta;
    private final String keystoreClave;

    private final SecureRandom random = new SecureRandom();
    private final AtomicInteger conexionesActivas = new AtomicInteger(0);
    private final ConcurrentHashMap<String, ControlServidor> servidores = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SesionPendiente> pendientes = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile ServerSocket serverSocket;
    private volatile boolean activo = false;

    public SigiloRelay(int puerto, String tokenRequerido, int maxConexiones, String keystoreRuta, String keystoreClave) {
        this.puerto = puerto;
        this.tokenRequerido = tokenRequerido == null ? "" : tokenRequerido.trim();
        this.maxConexiones = Math.max(8, maxConexiones);
        this.keystoreRuta = keystoreRuta == null ? "" : keystoreRuta.trim();
        this.keystoreClave = keystoreClave == null ? "" : keystoreClave;
    }

    public static void main(String[] args) throws Exception {
        int puerto = leerPuertoEnv(45922);
        String token = env("RELAY_TOKEN", "");
        int maxConns = leerIntEnv("RELAY_MAX_CONNS", 256);
        String ks = env("RELAY_TLS_KEYSTORE", "");
        String ksPass = env("RELAY_TLS_PASSWORD", "");

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port", "-p" -> {
                    if (i + 1 < args.length) puerto = Integer.parseInt(args[++i]);
                }
                case "--token", "-t" -> {
                    if (i + 1 < args.length) token = args[++i];
                }
                case "--max-conns" -> {
                    if (i + 1 < args.length) maxConns = Integer.parseInt(args[++i]);
                }
                case "--keystore" -> {
                    if (i + 1 < args.length) ks = args[++i];
                }
                case "--keystore-pass" -> {
                    if (i + 1 < args.length) ksPass = args[++i];
                }
            }
        }

        SigiloRelay relay = new SigiloRelay(puerto, token, maxConns, ks, ksPass);
        Runtime.getRuntime().addShutdownHook(new Thread(relay::detener));
        relay.iniciarYServir();
    }

    public void iniciarAsync() throws Exception {
        abrirServerSocket();
        pool.execute(this::bucleAceptacion);
    }

    public void iniciarYServir() throws Exception {
        abrirServerSocket();
        bucleAceptacion();
    }

    public int obtenerPuertoActivo() {
        ServerSocket ss = this.serverSocket;
        return ss != null ? ss.getLocalPort() : -1;
    }

    public void detener() {
        activo = false;
        cerrarSilencioso(serverSocket);
        for (ControlServidor cs : servidores.values()) {
            cs.cerrar();
        }
        servidores.clear();
        for (SesionPendiente sp : pendientes.values()) {
            sp.futuroSocketServidor.completeExceptionally(new IOException("Relay detenido."));
        }
        pendientes.clear();
        pool.shutdownNow();
    }

    private void abrirServerSocket() throws Exception {
        if (!keystoreRuta.isEmpty()) {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (FileInputStream fis = new FileInputStream(keystoreRuta)) {
                ks.load(fis, keystoreClave.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, keystoreClave.toCharArray());
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            SSLServerSocket ssl = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
            ssl.setReuseAddress(true);
            ssl.bind(new InetSocketAddress(puerto));
            this.serverSocket = ssl;
        } else {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(puerto));
            this.serverSocket = ss;
        }
        this.activo = true;
        log("SigiloRelay escuchando en TCP :" + serverSocket.getLocalPort()
                + (keystoreRuta.isEmpty() ? " (TCP)" : " (TLS)")
                + (tokenRequerido.isEmpty() ? " [sin token]" : " [token activo]"));
    }

    private void bucleAceptacion() {
        ServerSocket ss = this.serverSocket;
        while (activo && ss != null && !ss.isClosed()) {
            try {
                Socket socket = ss.accept();
                if (conexionesActivas.incrementAndGet() > maxConexiones) {
                    conexionesActivas.decrementAndGet();
                    cerrarSilencioso(socket);
                    continue;
                }
                pool.execute(() -> atenderSocket(socket));
            } catch (IOException e) {
                if (activo) {
                    log("Error en accept(): " + e.getMessage());
                }
            }
        }
    }

    private void atenderSocket(Socket socket) {
        boolean propiedadTransferida = false;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(TIMEOUT_HANDSHAKE_MS);

            // Sin BufferedInputStream para no pre-leer bytes del tráfico binario posterior al BRIDGE_OK.
            DataInputStream entrada = new DataInputStream(socket.getInputStream());
            DataOutputStream salida = new DataOutputStream(socket.getOutputStream());

            Map<String, String> msg = leerTrama(entrada);
            String op = msg.getOrDefault("op", "");
            String token = msg.getOrDefault("token", "");

            if (!tokenValido(token)) {
                escribirTrama(salida, mapOf("op", "ERROR", "msg", "Token de Relay inválido."));
                return;
            }

            switch (op) {
                case "PING" -> escribirTrama(salida, mapOf("op", "PONG"));
                case "REGISTER" -> {
                    String serverId = limpiarId(msg.get("serverId"));
                    if (serverId.isEmpty()) {
                        escribirTrama(salida, mapOf("op", "ERROR", "msg", "serverId requerido."));
                        return;
                    }
                    atenderControlServidor(serverId, socket, entrada, salida);
                }
                case "CONNECT" -> {
                    String serverId = limpiarId(msg.get("serverId"));
                    if (serverId.isEmpty()) {
                        escribirTrama(salida, mapOf("op", "ERROR", "msg", "serverId requerido."));
                        return;
                    }
                    propiedadTransferida = atenderConexionCliente(serverId, socket, salida);
                }
                case "JOIN_SERVER" -> {
                    String sessionId = limpiarId(msg.get("sessionId"));
                    if (sessionId.isEmpty()) {
                        escribirTrama(salida, mapOf("op", "ERROR", "msg", "sessionId requerido."));
                        return;
                    }
                    propiedadTransferida = atenderUnionServidor(sessionId, socket, salida);
                }
                default -> escribirTrama(salida, mapOf("op", "ERROR", "msg", "Operación Relay no soportada."));
            }
        } catch (Exception ignored) {
        } finally {
            if (!propiedadTransferida) {
                cerrarSilencioso(socket);
                conexionesActivas.decrementAndGet();
            }
        }
    }

    private void atenderControlServidor(String serverId, Socket socket, DataInputStream entrada, DataOutputStream salida)
            throws IOException {
        ControlServidor nuevo = new ControlServidor(serverId, socket, salida);
        ControlServidor previo = servidores.put(serverId, nuevo);
        if (previo != null) {
            previo.cerrar();
        }
        nuevo.enviar(mapOf("op", "REGISTERED", "serverId", serverId));
        log("Servidor registrado en Relay: " + serverId);

        socket.setSoTimeout(TIMEOUT_CONTROL_MS);
        try {
            while (activo && !socket.isClosed()) {
                Map<String, String> trama;
                try {
                    trama = leerTrama(entrada);
                } catch (SocketTimeoutException e) {
                    break;
                }
                String op = trama.getOrDefault("op", "");
                if ("PING".equals(op)) {
                    nuevo.enviar(mapOf("op", "PONG"));
                } else if ("CLOSE".equals(op)) {
                    break;
                }
            }
        } finally {
            servidores.remove(serverId, nuevo);
            nuevo.cerrar();
            log("Servidor desconectado del Relay: " + serverId);
        }
    }

    private boolean atenderConexionCliente(String serverId, Socket socketCliente, DataOutputStream salidaCliente)
            throws IOException {
        ControlServidor control = servidores.get(serverId);
        if (control == null || control.socket.isClosed()) {
            escribirTrama(salidaCliente, mapOf("op", "ERROR", "msg", "El Servidor no está conectado al Relay."));
            return false;
        }

        String sessionId = generarHex(12);
        SesionPendiente sesion = new SesionPendiente(sessionId);
        pendientes.put(sessionId, sesion);

        try {
            control.enviar(mapOf("op", "ACCEPT", "sessionId", sessionId));
        } catch (IOException e) {
            pendientes.remove(sessionId, sesion);
            servidores.remove(serverId, control);
            control.cerrar();
            escribirTrama(salidaCliente, mapOf("op", "ERROR", "msg", "El canal de control del Servidor cayó."));
            return false;
        }

        Socket socketServidor;
        try {
            socketServidor = sesion.futuroSocketServidor.get(TIMEOUT_ESPERA_SERVIDOR_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            pendientes.remove(sessionId, sesion);
            escribirTrama(salidaCliente, mapOf("op", "ERROR", "msg", "El Servidor no respondió a tiempo en el Relay."));
            return false;
        } finally {
            pendientes.remove(sessionId, sesion);
        }

        try {
            DataOutputStream salidaServidor = new DataOutputStream(socketServidor.getOutputStream());
            escribirTrama(salidaServidor, mapOf("op", "BRIDGE_OK", "sessionId", sessionId));
            escribirTrama(salidaCliente, mapOf("op", "BRIDGE_OK", "sessionId", sessionId));

            socketCliente.setSoTimeout(0);
            socketServidor.setSoTimeout(0);

            // Empalme bidireccional puro: el Relay nunca descifra ni interpreta el tráfico Sigilo.
            pool.execute(() -> empalmar(socketCliente, socketServidor));
            return true;
        } catch (IOException e) {
            cerrarSilencioso(socketServidor);
            conexionesActivas.decrementAndGet();
            return false;
        }
    }

    private boolean atenderUnionServidor(String sessionId, Socket socketServidor, DataOutputStream salidaServidor)
            throws IOException {
        SesionPendiente sesion = pendientes.remove(sessionId);
        if (sesion == null) {
            escribirTrama(salidaServidor, mapOf("op", "ERROR", "msg", "Sesión expirada o inexistente."));
            return false;
        }
        if (!sesion.futuroSocketServidor.complete(socketServidor)) {
            escribirTrama(salidaServidor, mapOf("op", "ERROR", "msg", "Sesión ya atendida."));
            return false;
        }
        return true;
    }

    private void empalmar(Socket a, Socket b) {
        Thread hiloBa = new Thread(() -> copiarHastaCierre(b, a), "relay-pipe-ba");
        hiloBa.setDaemon(true);
        hiloBa.start();
        try {
            copiarHastaCierre(a, b);
            try {
                hiloBa.join(2_000L);
            } catch (InterruptedException ignored) {
            }
        } finally {
            cerrarSilencioso(a);
            cerrarSilencioso(b);
            conexionesActivas.addAndGet(-2);
        }
    }

    private static void copiarHastaCierre(Socket origen, Socket destino) {
        byte[] buf = new byte[BUFFER_PIPE];
        try {
            InputStream in = origen.getInputStream();
            OutputStream out = destino.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
            try {
                destino.shutdownOutput();
            } catch (Exception ignored) {
            }
        } catch (IOException ignored) {
        }
    }

    private boolean tokenValido(String recibido) {
        if (tokenRequerido.isEmpty()) return true;
        if (recibido == null) return false;
        return MessageDigest.isEqual(
                tokenRequerido.getBytes(StandardCharsets.UTF_8),
                recibido.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    private String generarHex(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private static String limpiarId(String valor) {
        if (valor == null) return "";
        String limpio = valor.trim();
        if (limpio.length() > 64) return "";
        for (int i = 0; i < limpio.length(); i++) {
            char c = limpio.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return "";
        }
        return limpio;
    }

    // --- Serialización JSON minimalista con prefijo de longitud de 4 bytes (compatible con ProtocoloWan) ---

    static void escribirTrama(DataOutputStream salida, Map<String, String> campos) throws IOException {
        StringBuilder sb = new StringBuilder("{");
        boolean primero = true;
        for (Map.Entry<String, String> e : campos.entrySet()) {
            if (!primero) sb.append(',');
            primero = false;
            sb.append('"').append(escaparJson(e.getKey())).append("\":\"")
                    .append(escaparJson(e.getValue() == null ? "" : e.getValue())).append('"');
        }
        sb.append('}');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        salida.writeInt(bytes.length);
        salida.write(bytes);
        salida.flush();
    }

    static Map<String, String> leerTrama(DataInputStream entrada) throws IOException {
        int len = entrada.readInt();
        if (len <= 0 || len > MAX_HANDSHAKE_BYTES) {
            throw new IOException("Trama Relay inválida (" + len + " bytes).");
        }
        byte[] bytes = new byte[len];
        entrada.readFully(bytes);
        return parsearJsonPlano(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String escaparJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Map<String, String> parsearJsonPlano(String json) throws IOException {
        Map<String, String> map = new HashMap<>();
        int i = 0;
        int n = json.length();
        while (i < n && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= n || json.charAt(i) != '{') throw new IOException("JSON inválido.");
        i++;
        while (i < n) {
            while (i < n && (Character.isWhitespace(json.charAt(i)) || json.charAt(i) == ',')) i++;
            if (i >= n || json.charAt(i) == '}') break;
            int[] next = new int[1];
            String clave = leerCadenaJson(json, i, next);
            i = next[0];
            while (i < n && Character.isWhitespace(json.charAt(i))) i++;
            if (i >= n || json.charAt(i) != ':') throw new IOException("JSON inválido.");
            i++;
            while (i < n && Character.isWhitespace(json.charAt(i))) i++;
            String valor;
            if (i < n && json.charAt(i) == '"') {
                valor = leerCadenaJson(json, i, next);
                i = next[0];
            } else {
                int inicio = i;
                while (i < n && json.charAt(i) != ',' && json.charAt(i) != '}' && !Character.isWhitespace(json.charAt(i))) {
                    i++;
                }
                valor = json.substring(inicio, i);
            }
            map.put(clave, valor);
        }
        return map;
    }

    private static String leerCadenaJson(String s, int inicio, int[] finOut) throws IOException {
        if (inicio >= s.length() || s.charAt(inicio) != '"') throw new EOFException("Se esperaba '\"'.");
        StringBuilder sb = new StringBuilder();
        int i = inicio + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                finOut[0] = i;
                return sb.toString();
            }
            if (c == '\\' && i < s.length()) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
        }
        throw new EOFException("Cadena JSON sin cerrar.");
    }

    private static Map<String, String> mapOf(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static int leerPuertoEnv(int defecto) {
        String p = env("RELAY_PORT", "");
        if (p.isEmpty()) p = env("PORT", "");
        try {
            return p.isEmpty() ? defecto : Integer.parseInt(p);
        } catch (NumberFormatException e) {
            return defecto;
        }
    }

    private static int leerIntEnv(String nombre, int defecto) {
        String v = env(nombre, "");
        try {
            return v.isEmpty() ? defecto : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return defecto;
        }
    }

    private static String env(String nombre, String defecto) {
        String v = System.getenv(nombre);
        return v == null ? defecto : v.trim();
    }

    private static void cerrarSilencioso(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    private static void log(String mensaje) {
        System.out.println("[SigiloRelay] " + mensaje);
    }

    private static final class ControlServidor {
        final String serverId;
        final Socket socket;
        final DataOutputStream salida;
        final Object lock = new Object();

        ControlServidor(String serverId, Socket socket, DataOutputStream salida) {
            this.serverId = serverId;
            this.socket = socket;
            this.salida = salida;
        }

        void enviar(Map<String, String> trama) throws IOException {
            synchronized (lock) {
                escribirTrama(salida, trama);
            }
        }

        void cerrar() {
            cerrarSilencioso(socket);
        }
    }

    private static final class SesionPendiente {
        final String sessionId;
        final CompletableFuture<Socket> futuroSocketServidor = new CompletableFuture<>();

        SesionPendiente(String sessionId) {
            this.sessionId = sessionId;
        }
    }
}
