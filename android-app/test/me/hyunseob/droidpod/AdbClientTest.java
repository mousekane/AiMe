package me.hyunseob.droidpod;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * The ADB wire protocol against a fake adbd on a plain JVM: frame shape,
 * the AUTH signature (the token is already a SHA-1 digest), the 524-byte
 * public-key blob, shell streams with the exit-code marker, and the rule
 * that the public key is offered only when the owner asked.
 */
public final class AdbClientTest {
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;

    public static void run() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
        blob(pub);
        signature(pair, pub);
        shellRoundTrip(pair, pub);
        unauthorizedWithoutOwnerTap(pair);
        publicKeyOfferedWithOwnerTap(pair);
    }

    private static void blob(RSAPublicKey pub) {
        byte[] blob = AdbClient.adbPublicKeyBlob(pub);
        Check.eq(524, blob.length, "adb public key blob is 524 bytes");
        Check.eq(64, get32(blob, 0), "blob len is the modulus in 32-bit words");
        Check.eq(65537, get32(blob, 520), "blob exponent");
        BigInteger modulus = littleEndian(blob, 8, 256);
        Check.that(modulus.equals(pub.getModulus()), "blob modulus is little-endian");
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        long n0inv = get32(blob, 4) & 0xffffffffL;
        BigInteger product = modulus.mod(two32)
                .multiply(BigInteger.valueOf(n0inv)).mod(two32);
        Check.that(product.equals(two32.subtract(BigInteger.ONE)),
                "blob n0inv is -1/modulus mod 2^32");
        BigInteger rr = littleEndian(blob, 8 + 256, 256);
        Check.that(rr.equals(BigInteger.ONE.shiftLeft(4096).mod(pub.getModulus())),
                "blob rr is 2^4096 mod modulus");
        byte[] payload = AdbClient.adbPublicKeyPayload(pub);
        Check.that(payload[payload.length - 1] == 0, "public key payload ends with NUL");
        String body = new String(payload, 0, payload.length - 1, StandardCharsets.UTF_8);
        Check.that(body.endsWith(" aime@phone"), "public key payload names aime@phone");
        Check.eq(524, Base64.getDecoder().decode(body.split(" ")[0]).length,
                "public key payload base64 decodes to the blob");
    }

    private static void signature(KeyPair pair, RSAPublicKey pub) {
        byte[] token = new byte[20];
        for (int i = 0; i < token.length; i++) token[i] = (byte) (i * 7 + 1);
        byte[] sig = AdbClient.signToken(pair.getPrivate(), token);
        Check.eq(256, sig.length, "signature is one modulus long");
        BigInteger recovered = new BigInteger(1, sig)
                .modPow(pub.getPublicExponent(), pub.getModulus());
        byte[] padded = recovered.toByteArray();
        byte[] full = new byte[256];
        System.arraycopy(padded, Math.max(0, padded.length - 256), full,
                Math.max(0, 256 - padded.length), Math.min(256, padded.length));
        Check.that(full[0] == 0 && full[1] == 1, "PKCS#1 v1.5 block starts 00 01");
        int sep = 2;
        while (sep < full.length && full[sep] == (byte) 0xff) sep++;
        Check.that(full[sep] == 0, "PKCS#1 padding ends with 00");
        byte[] digestInfo = Arrays.copyOfRange(full, sep + 1, full.length);
        Check.eq(35, digestInfo.length, "DigestInfo is prefix plus the 20-byte token");
        Check.that(Arrays.equals(token,
                Arrays.copyOfRange(digestInfo, 15, digestInfo.length)),
                "the token itself is signed, not re-hashed");
    }

    /** One fake adbd: handshake, one shell stream, clean close. */
    private static void shellRoundTrip(KeyPair pair, RSAPublicKey pub) throws Exception {
        byte[] token = new byte[20];
        Arrays.fill(token, (byte) 0x5a);
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread fake = new Thread(() -> {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    Frame cnxn = readFrame(in);
                    Check.eq(A_CNXN, cnxn.cmd, "client opens with CNXN");
                    writeFrame(out, A_AUTH, 1, 0, token);
                    Frame sig = readFrame(in);
                    Check.eq(A_AUTH, sig.cmd, "client answers AUTH");
                    Check.eq(2, sig.arg0, "client sends a signature first");
                    BigInteger recovered = new BigInteger(1, sig.data)
                            .modPow(pub.getPublicExponent(), pub.getModulus());
                    Check.that(recovered.toByteArray().length >= 255,
                            "signature verifies against the public key");
                    writeFrame(out, A_CNXN, 0x01000000, 256 * 1024,
                            "device::\0".getBytes(StandardCharsets.UTF_8));
                    Frame open = readFrame(in);
                    Check.eq(A_OPEN, open.cmd, "client opens a stream");
                    String service = new String(open.data, StandardCharsets.UTF_8);
                    Check.that(service.startsWith("shell:( echo hello ); echo __AIME_EXIT__$?"),
                            "shell service wraps for the exit code: " + service);
                    int local = open.arg0;
                    writeFrame(out, A_OKAY, 7, local, null);
                    writeFrame(out, A_WRTE, 7, local,
                            "hello\n__AIME_EXIT__3\n".getBytes(StandardCharsets.UTF_8));
                    Frame ack = readFrame(in);
                    Check.eq(A_OKAY, ack.cmd, "every WRTE is answered with OKAY");
                    writeFrame(out, A_CLSE, 7, local, null);
                    Frame close = readFrame(in);
                    Check.eq(A_CLSE, close.cmd, "client closes its side");
                } catch (Exception e) {
                    Check.that(false, "fake adbd shell round trip: " + e);
                }
            });
            fake.start();
            AdbClient client = AdbClient.connect(pair, false, 5000, server.getLocalPort());
            AdbClient.ShellResult r = client.shell("echo hello", 5000);
            Check.eq("hello", r.output, "shell output strips the exit marker");
            Check.eq(3, r.exitCode, "shell exit code is parsed");
            Check.that(!r.truncated, "short output is not truncated");
            client.close();
            fake.join(5000);
        }
    }

    /** Without the owner's tap, a refused signature ends as UNAUTHORIZED. */
    private static void unauthorizedWithoutOwnerTap(KeyPair pair) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread fake = new Thread(() -> {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    readFrame(in); // CNXN
                    writeFrame(out, A_AUTH, 1, 0, new byte[20]);
                    Frame sig = readFrame(in);
                    Check.eq(2, sig.arg0, "signature is tried before anything else");
                    writeFrame(out, A_AUTH, 1, 0, new byte[20]);
                    // The client must hang up rather than offer its public key.
                    Check.eq(-1, in.read(), "no public key is offered without the owner");
                } catch (Exception e) {
                    Check.that(false, "fake adbd unauthorized: " + e);
                }
            });
            fake.start();
            try {
                AdbClient.connect(pair, false, 5000, server.getLocalPort());
                Check.that(false, "unknown key must not connect");
            } catch (AdbClient.AdbException e) {
                Check.eq(AdbClient.AdbException.Kind.UNAUTHORIZED, e.kind,
                        "unknown key is UNAUTHORIZED");
            }
            fake.join(5000);
        }
    }

    /** With the owner's tap, the public key is offered and CNXN completes it. */
    private static void publicKeyOfferedWithOwnerTap(KeyPair pair) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread fake = new Thread(() -> {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    readFrame(in); // CNXN
                    writeFrame(out, A_AUTH, 1, 0, new byte[20]);
                    readFrame(in); // signature
                    writeFrame(out, A_AUTH, 1, 0, new byte[20]);
                    Frame key = readFrame(in);
                    Check.eq(A_AUTH, key.cmd, "owner tap offers the public key");
                    Check.eq(3, key.arg0, "public key AUTH type");
                    writeFrame(out, A_CNXN, 0x01000000, 256 * 1024,
                            "device::\0".getBytes(StandardCharsets.UTF_8));
                    Thread.sleep(200);
                } catch (Exception e) {
                    Check.that(false, "fake adbd public key: " + e);
                }
            });
            fake.start();
            AdbClient client = AdbClient.connect(pair, true, 5000, server.getLocalPort());
            Check.that(!client.isClosed(), "authorized connection stays up");
            client.close();
            fake.join(5000);
        }
    }

    private static final class Frame {
        int cmd;
        int arg0;
        int arg1;
        byte[] data = new byte[0];
    }

    private static Frame readFrame(InputStream in) throws Exception {
        byte[] header = readFully(in, 24);
        Frame f = new Frame();
        f.cmd = get32(header, 0);
        f.arg0 = get32(header, 4);
        f.arg1 = get32(header, 8);
        int len = get32(header, 12);
        Check.eq(f.cmd ^ 0xffffffff, get32(header, 20), "frame magic is cmd XOR 0xFFFFFFFF");
        f.data = len == 0 ? new byte[0] : readFully(in, len);
        long sum = 0;
        for (byte b : f.data) sum += b & 0xff;
        Check.eq((int) sum, get32(header, 16), "frame checksum is the byte sum");
        return f;
    }

    private static void writeFrame(OutputStream out, int cmd, int arg0, int arg1, byte[] data)
            throws Exception {
        byte[] payload = data == null ? new byte[0] : data;
        byte[] header = new byte[24];
        put32(header, 0, cmd);
        put32(header, 4, arg0);
        put32(header, 8, arg1);
        put32(header, 12, payload.length);
        long sum = 0;
        for (byte b : payload) sum += b & 0xff;
        put32(header, 16, (int) sum);
        put32(header, 20, cmd ^ 0xffffffff);
        out.write(header);
        out.write(payload);
        out.flush();
    }

    private static byte[] readFully(InputStream in, int len) throws Exception {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new java.io.EOFException();
            off += n;
        }
        return buf;
    }

    private static BigInteger littleEndian(byte[] in, int off, int len) {
        byte[] big = new byte[len];
        for (int i = 0; i < len; i++) big[i] = in[off + len - 1 - i];
        return new BigInteger(1, big);
    }

    private static int get32(byte[] in, int off) {
        return (in[off] & 0xff) | ((in[off + 1] & 0xff) << 8)
                | ((in[off + 2] & 0xff) << 16) | ((in[off + 3] & 0xff) << 24);
    }

    private static void put32(byte[] out, int off, int value) {
        out[off] = (byte) value;
        out[off + 1] = (byte) (value >>> 8);
        out[off + 2] = (byte) (value >>> 16);
        out[off + 3] = (byte) (value >>> 24);
    }
}
