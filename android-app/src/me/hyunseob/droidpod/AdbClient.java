package me.hyunseob.droidpod;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.math.BigInteger;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * A minimal ADB wire-protocol client, written from the protocol definition
 * with no third-party code: 24-byte little-endian headers (command, arg0,
 * arg1, data length, checksum as the plain byte sum, magic as command
 * XOR 0xFFFFFFFF), CNXN/AUTH handshake, and {@code shell:} streams where
 * every WRTE frame is answered with OKAY.
 *
 * <p>It only ever talks to adbd on this same phone (127.0.0.1:5555, the
 * classic TCP debug port the owner opens themselves). The public key is
 * offered — the step that makes Android show the "allow USB debugging?"
 * prompt — only when the caller says the owner asked for it on the phone's
 * own screen; an MCP call never triggers that prompt.
 */
final class AdbClient {
    static final int PORT = 5555;

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int PROTOCOL_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 256 * 1024;
    /** Shell output kept for the caller; the rest is read and dropped. */
    static final int OUTPUT_CAP = 64 * 1024;
    /** Tail kept so the exit-code marker survives a truncated flood. */
    private static final int TAIL_CAP = 4096;
    static final String EXIT_MARKER = "__AIME_EXIT__";

    /** Why a connection or a shell run failed, in caller-facing terms. */
    static final class AdbException extends Exception {
        enum Kind { PORT_CLOSED, UNAUTHORIZED, TIMEOUT, FAILED }

        final Kind kind;

        AdbException(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }
    }

    static final class ShellResult {
        String output = "";
        int exitCode = -1;
        boolean truncated;
    }

    private static final class Message {
        int cmd;
        int arg0;
        int arg1;
        byte[] data = new byte[0];
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int nextLocalId = 1;
    private volatile boolean closed;

    private AdbClient(Socket socket) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    boolean isClosed() {
        return closed || socket.isClosed();
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** TCP reachability only: connect and hang up. Never sends CNXN, so it can never prompt. */
    static boolean probePort(int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Connects and authenticates. {@code allowPublicKey} is the owner's
     * on-phone "connect / authorize" tap: without it, a key adbd does not
     * know yet fails as UNAUTHORIZED instead of prompting. The whole
     * handshake, prompt included, must finish within {@code timeoutMs}.
     */
    static AdbClient connect(KeyPair pair, boolean allowPublicKey, long timeoutMs)
            throws AdbException {
        return connect(pair, allowPublicKey, timeoutMs, PORT);
    }

    static AdbClient connect(KeyPair pair, boolean allowPublicKey, long timeoutMs, int port)
            throws AdbException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", port),
                    (int) Math.max(200, Math.min(3000, remainingMs(deadline))));
        } catch (ConnectException e) {
            closeQuietly(socket);
            throw new AdbException(AdbException.Kind.PORT_CLOSED,
                    "Nothing listens on 127.0.0.1:" + port + ".");
        } catch (SocketTimeoutException e) {
            closeQuietly(socket);
            throw new AdbException(AdbException.Kind.TIMEOUT, "Connecting to adbd timed out.");
        } catch (IOException e) {
            closeQuietly(socket);
            throw new AdbException(AdbException.Kind.FAILED, "Could not reach adbd.");
        }
        AdbClient client;
        try {
            client = new AdbClient(socket);
        } catch (IOException e) {
            closeQuietly(socket);
            throw new AdbException(AdbException.Kind.FAILED, "Could not reach adbd.");
        }
        try {
            client.handshake(pair, allowPublicKey, deadline);
            return client;
        } catch (AdbException e) {
            client.close();
            throw e;
        }
    }

    private void handshake(KeyPair pair, boolean allowPublicKey, long deadline)
            throws AdbException {
        send(A_CNXN, PROTOCOL_VERSION, MAX_PAYLOAD,
                "host::\0".getBytes(StandardCharsets.UTF_8), deadline);
        boolean signed = false;
        boolean offeredKey = false;
        while (true) {
            Message m;
            try {
                m = read(deadline);
            } catch (AdbException e) {
                // adbd hanging up after the signature or the public key is
                // how a refused authorization ends on some versions.
                if (e.kind == AdbException.Kind.FAILED && (signed || offeredKey)) {
                    throw new AdbException(AdbException.Kind.UNAUTHORIZED,
                            "adbd does not know AiMe's key yet.");
                }
                throw e;
            }
            if (m.cmd == A_CNXN) return;
            if (m.cmd != A_AUTH || m.arg0 != AUTH_TOKEN) {
                throw new AdbException(AdbException.Kind.FAILED,
                        "adbd answered the handshake unexpectedly.");
            }
            if (!signed) {
                // The token is a SHA-1 digest; sign it as-is (see signToken).
                send(A_AUTH, AUTH_SIGNATURE, 0,
                        signToken(pair.getPrivate(), m.data), deadline);
                signed = true;
            } else if (allowPublicKey && !offeredKey) {
                // Signature refused: the key is unknown. Offering the public
                // key is what makes Android ask the owner; only the owner's
                // own tap on the phone may cause that.
                send(A_AUTH, AUTH_RSAPUBLICKEY, 0,
                        adbPublicKeyPayload((RSAPublicKey) pair.getPublic()), deadline);
                offeredKey = true;
            } else {
                throw new AdbException(AdbException.Kind.UNAUTHORIZED,
                        "adbd does not know AiMe's key yet.");
            }
        }
    }

    /**
     * Runs one shell command on a fresh stream of this connection and waits
     * for it to finish. The command is wrapped so its exit code comes back
     * as a trailing marker line, which is stripped from the output. On
     * timeout the whole connection is closed: a half-read stream cannot be
     * reused, and closing is what stops the shell on the phone.
     */
    ShellResult shell(String command, long timeoutMs) throws AdbException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        int localId = nextLocalId++;
        String wrapped = "( " + command + " ); echo " + EXIT_MARKER + "$?";
        send(A_OPEN, localId, 0,
                ("shell:" + wrapped + "\0").getBytes(StandardCharsets.UTF_8), deadline);
        int remoteId = -1;
        boolean opened = false;
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        byte[] tail = new byte[TAIL_CAP];
        int tailLen = 0;
        long total = 0;
        try {
            while (true) {
                Message m = read(deadline);
                if (m.cmd == A_OKAY && m.arg1 == localId) {
                    remoteId = m.arg0;
                    opened = true;
                } else if (m.cmd == A_WRTE && m.arg1 == localId) {
                    if (remoteId < 0) remoteId = m.arg0;
                    total += m.data.length;
                    int room = OUTPUT_CAP - head.size();
                    if (room > 0) head.write(m.data, 0, Math.min(room, m.data.length));
                    if (m.data.length >= TAIL_CAP) {
                        System.arraycopy(m.data, m.data.length - TAIL_CAP, tail, 0, TAIL_CAP);
                        tailLen = TAIL_CAP;
                    } else {
                        int shift = Math.max(0, tailLen + m.data.length - TAIL_CAP);
                        if (shift > 0) {
                            System.arraycopy(tail, shift, tail, 0, tailLen - shift);
                            tailLen -= shift;
                        }
                        System.arraycopy(m.data, 0, tail, tailLen, m.data.length);
                        tailLen += m.data.length;
                    }
                    send(A_OKAY, localId, remoteId, null, deadline);
                } else if (m.cmd == A_CLSE && m.arg1 == localId) {
                    if (!opened) {
                        throw new AdbException(AdbException.Kind.FAILED,
                                "adbd refused the shell stream.");
                    }
                    try {
                        send(A_CLSE, localId, remoteId, null, deadline);
                    } catch (AdbException ignored) {
                        // The stream is over either way.
                    }
                    break;
                }
                // Anything for another stream is not ours; streams run one at
                // a time on this connection, so there should be none.
            }
        } catch (AdbException e) {
            if (e.kind == AdbException.Kind.TIMEOUT) close();
            throw e;
        }
        ShellResult result = new ShellResult();
        result.truncated = total > OUTPUT_CAP;
        String tailText = new String(tail, 0, tailLen, StandardCharsets.UTF_8);
        result.exitCode = parseExitCode(tailText);
        String output = new String(head.toByteArray(), StandardCharsets.UTF_8);
        output = stripExitMarker(output);
        if (result.truncated) output += "\n[truncated at 64 KiB]";
        result.output = output;
        return result;
    }

    private static int parseExitCode(String text) {
        int at = text.lastIndexOf(EXIT_MARKER);
        if (at < 0) return -1;
        int i = at + EXIT_MARKER.length();
        int value = 0;
        boolean any = false;
        while (i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
            value = value * 10 + (text.charAt(i) - '0');
            any = true;
            i++;
        }
        return any ? value : -1;
    }

    private static String stripExitMarker(String output) {
        int at = output.lastIndexOf(EXIT_MARKER);
        if (at < 0) return output;
        // Only the marker line our wrapper echoed: at the start or after a
        // newline, followed by digits and nothing but the final newline.
        if (at > 0 && output.charAt(at - 1) != '\n') return output;
        String rest = output.substring(at + EXIT_MARKER.length()).trim();
        if (rest.isEmpty() || !rest.chars().allMatch(Character::isDigit)) return output;
        return at == 0 ? "" : output.substring(0, at - 1);
    }

    private void send(int cmd, int arg0, int arg1, byte[] data, long deadline)
            throws AdbException {
        byte[] payload = data == null ? new byte[0] : data;
        byte[] header = new byte[24];
        put32(header, 0, cmd);
        put32(header, 4, arg0);
        put32(header, 8, arg1);
        put32(header, 12, payload.length);
        long checksum = 0;
        for (byte b : payload) checksum += b & 0xff;
        put32(header, 16, (int) checksum);
        put32(header, 20, cmd ^ 0xffffffff);
        try {
            socket.setSoTimeout((int) Math.max(1, remainingMs(deadline)));
            out.write(header);
            if (payload.length > 0) out.write(payload);
            out.flush();
        } catch (SocketTimeoutException e) {
            throw new AdbException(AdbException.Kind.TIMEOUT, "Writing to adbd timed out.");
        } catch (IOException e) {
            throw new AdbException(AdbException.Kind.FAILED, "The adbd connection broke.");
        }
    }

    private Message read(long deadline) throws AdbException {
        byte[] header = readFully(24, deadline);
        Message m = new Message();
        m.cmd = get32(header, 0);
        m.arg0 = get32(header, 4);
        m.arg1 = get32(header, 8);
        int len = get32(header, 12);
        int checksum = get32(header, 16);
        int magic = get32(header, 20);
        if (magic != (m.cmd ^ 0xffffffff) || len < 0 || len > MAX_PAYLOAD * 4) {
            throw new AdbException(AdbException.Kind.FAILED, "adbd sent a malformed frame.");
        }
        m.data = len == 0 ? new byte[0] : readFully(len, deadline);
        long sum = 0;
        for (byte b : m.data) sum += b & 0xff;
        if ((int) sum != checksum) {
            throw new AdbException(AdbException.Kind.FAILED, "adbd sent a corrupt frame.");
        }
        return m;
    }

    private byte[] readFully(int len, long deadline) throws AdbException {
        byte[] buf = new byte[len];
        int off = 0;
        try {
            while (off < len) {
                long left = remainingMs(deadline);
                if (left <= 0) {
                    throw new AdbException(AdbException.Kind.TIMEOUT,
                            "Waiting for adbd timed out.");
                }
                socket.setSoTimeout((int) Math.max(1, left));
                int n = in.read(buf, off, len - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
        } catch (SocketTimeoutException e) {
            throw new AdbException(AdbException.Kind.TIMEOUT, "Waiting for adbd timed out.");
        } catch (EOFException e) {
            throw new AdbException(AdbException.Kind.FAILED,
                    "adbd closed the connection.");
        } catch (IOException e) {
            throw new AdbException(AdbException.Kind.FAILED, "The adbd connection broke.");
        }
        return buf;
    }

    private static long remainingMs(long deadlineNanos) {
        return (deadlineNanos - System.nanoTime()) / 1_000_000L;
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void put32(byte[] out, int off, int value) {
        out[off] = (byte) value;
        out[off + 1] = (byte) (value >>> 8);
        out[off + 2] = (byte) (value >>> 16);
        out[off + 3] = (byte) (value >>> 24);
    }

    private static void putLittleEndian(byte[] out, int off, BigInteger value, int len) {
        byte[] big = value.toByteArray();
        for (int i = 0; i < len; i++) {
            int src = big.length - 1 - i;
            out[off + i] = src >= 0 ? big[src] : 0;
        }
    }

    private static int get32(byte[] in, int off) {
        return (in[off] & 0xff) | ((in[off + 1] & 0xff) << 8)
                | ((in[off + 2] & 0xff) << 16) | ((in[off + 3] & 0xff) << 24);
    }

    /**
     * The public key in ADB's own format: a 524-byte struct of
     * {@code len} (modulus length in 32-bit words), {@code n0inv}
     * (-1/modulus mod 2^32), the modulus and {@code rr} (2^4096 mod modulus),
     * both little-endian, and the exponent. adbd verifies signatures against
     * this Montgomery form, so every field has to be exact.
     */
    static byte[] adbPublicKeyBlob(RSAPublicKey pub) {
        BigInteger modulus = pub.getModulus();
        int words = 2048 / 32;
        byte[] out = new byte[524];
        put32(out, 0, words);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = modulus.mod(two32).modInverse(two32).negate().mod(two32);
        put32(out, 4, (int) n0inv.longValue());
        putLittleEndian(out, 8, modulus, 256);
        BigInteger rr = BigInteger.ONE.shiftLeft(2 * 2048).mod(modulus);
        putLittleEndian(out, 8 + 256, rr, 256);
        put32(out, 8 + 512, (int) pub.getPublicExponent().longValue());
        return out;
    }

    /** The AUTH public-key payload: base64 blob, a name adbd shows, and a NUL. */
    static byte[] adbPublicKeyPayload(RSAPublicKey pub) {
        String body = Base64.getEncoder().encodeToString(adbPublicKeyBlob(pub)) + " aime@phone";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] out = Arrays.copyOf(bytes, bytes.length + 1);
        out[bytes.length] = 0;
        return out;
    }

    /**
     * Signs an AUTH token. The token is already a SHA-1 digest, so the
     * signature is a raw PKCS#1 v1.5 private-key operation over the
     * DigestInfo prefix plus the token; hashing again (SHA1withRSA) would
     * produce a signature adbd rejects. Done with BigInteger so no provider
     * can refuse NoPadding with a private key.
     */
    static byte[] signToken(PrivateKey priv, byte[] token) {
        byte[] prefix = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x10
        };
        int size = 256;
        byte[] padded = new byte[size];
        padded[0] = 0;
        padded[1] = 1;
        int digestInfoLen = prefix.length + token.length;
        int psLen = size - digestInfoLen - 3;
        Arrays.fill(padded, 2, 2 + psLen, (byte) 0xff);
        padded[2 + psLen] = 0;
        System.arraycopy(prefix, 0, padded, 3 + psLen, prefix.length);
        System.arraycopy(token, 0, padded, 3 + psLen + prefix.length, token.length);
        BigInteger m = new BigInteger(1, padded);
        BigInteger s;
        if (priv instanceof RSAPrivateCrtKey) {
            RSAPrivateCrtKey crt = (RSAPrivateCrtKey) priv;
            BigInteger p = crt.getPrimeP();
            BigInteger q = crt.getPrimeQ();
            BigInteger m1 = m.modPow(crt.getPrimeExponentP(), p);
            BigInteger m2 = m.modPow(crt.getPrimeExponentQ(), q);
            BigInteger h = crt.getCrtCoefficient().multiply(m1.subtract(m2)).mod(p);
            s = m2.add(h.multiply(q));
        } else {
            java.security.interfaces.RSAPrivateKey rsa =
                    (java.security.interfaces.RSAPrivateKey) priv;
            s = m.modPow(rsa.getPrivateExponent(), rsa.getModulus());
        }
        byte[] raw = s.toByteArray();
        byte[] out = new byte[size];
        int copy = Math.min(raw.length, size);
        System.arraycopy(raw, raw.length - copy, out, size - copy, copy);
        return out;
    }

    // Kept for the frame-shape check in tests on a plain JVM.
    static byte[] frameForTest(int cmd, int arg0, int arg1, byte[] data) {
        byte[] payload = data == null ? new byte[0] : data;
        byte[] out = Arrays.copyOf(new byte[24], 24 + payload.length);
        put32(out, 0, cmd);
        put32(out, 4, arg0);
        put32(out, 8, arg1);
        put32(out, 12, payload.length);
        long checksum = 0;
        for (byte b : payload) checksum += b & 0xff;
        put32(out, 16, (int) checksum);
        put32(out, 20, cmd ^ 0xffffffff);
        System.arraycopy(payload, 0, out, 24, payload.length);
        return out;
    }
}
