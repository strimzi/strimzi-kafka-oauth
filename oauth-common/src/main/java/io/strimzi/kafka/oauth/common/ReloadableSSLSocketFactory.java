/*
 * Copyright 2017-2026, Strimzi authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.strimzi.kafka.oauth.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSocketFactory;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * An {@link SSLSocketFactory} that picks up changes to a file based truststore at runtime.
 * <p>
 * It wraps a delegate factory created from the truststore file. On every {@code createSocket()} call it checks
 * the file's last modification time and size, and if either changed since the current delegate was created,
 * a new delegate is created from the file and swapped in. This allows a rotated CA certificate to take effect
 * without restarting the Kafka broker.
 * <p>
 * If reloading fails (for example because the file is temporarily missing or only partially written), the
 * previously created delegate is kept. The failed reload is not retried until the file's last modification
 * time or size changes again, so a broken truststore does not cause a reload attempt (and a WARN log)
 * on every call.
 * <p>
 * Including the size in the check makes detection more robust on file systems with coarse timestamp
 * granularity, but a file replaced with different content of the same size within the same timestamp tick
 * may still not be picked up.
 */
public class ReloadableSSLSocketFactory extends SSLSocketFactory {

    private static final Logger log = LoggerFactory.getLogger(ReloadableSSLSocketFactory.class);

    private final File truststoreFile;
    private final Supplier<SSLSocketFactory> factorySupplier;
    private final Object reloadLock = new Object();

    private volatile SSLSocketFactory delegate;
    private volatile FileState lastState;

    /**
     * Create a new instance wrapping a delegate created by the given supplier.
     * The initial delegate is created eagerly, so an unusable truststore fails fast, the same way it does
     * without reloading.
     *
     * @param truststoreFile The truststore file to watch for changes
     * @param factorySupplier A supplier that creates a new delegate factory from the current truststore file content
     */
    public ReloadableSSLSocketFactory(File truststoreFile, Supplier<SSLSocketFactory> factorySupplier) {
        this.truststoreFile = truststoreFile;
        this.factorySupplier = factorySupplier;
        // Capture the file state before creating the delegate, so a file replaced in between is detected as changed
        this.lastState = currentState();
        this.delegate = factorySupplier.get();
    }

    private FileState currentState() {
        return new FileState(truststoreFile.lastModified(), truststoreFile.length());
    }

    private SSLSocketFactory getDelegate() {
        FileState state = currentState();
        if (!state.equals(lastState)) {
            synchronized (reloadLock) {
                state = currentState();
                if (!state.equals(lastState)) {
                    try {
                        // Record the new file state before reloading, so a broken truststore
                        // is not retried (and WARN logged) on every call until the file changes again.
                        lastState = state;
                        SSLSocketFactory fresh = factorySupplier.get();
                        delegate = fresh;
                        log.info("Reloaded truststore: {}", truststoreFile);
                    } catch (RuntimeException e) {
                        log.warn("Failed to reload truststore: {} - keeping the previously loaded truststore", truststoreFile, e);
                    }
                }
            }
        }
        return delegate;
    }

    private static final class FileState {
        private final long lastModified;
        private final long length;

        FileState(long lastModified, long length) {
            this.lastModified = lastModified;
            this.length = length;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FileState)) {
                return false;
            }
            FileState other = (FileState) o;
            return lastModified == other.lastModified && length == other.length;
        }

        @Override
        public int hashCode() {
            return Objects.hash(lastModified, length);
        }
    }

    @Override
    public String toString() {
        // Keep logs stable (Object.toString would include an identity hash).
        return "ReloadableSSLSocketFactory";
    }

    /**
     * Get the delegate factory currently in use. Exposed for tests.
     *
     * @return The current delegate factory
     */
    SSLSocketFactory currentDelegate() {
        return delegate;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return getDelegate().createSocket();
    }

    @Override
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
        return getDelegate().createSocket(socket, host, port, autoClose);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return getDelegate().createSocket(host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return getDelegate().createSocket(host, port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return getDelegate().createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return getDelegate().createSocket(address, port, localAddress, localPort);
    }
}
