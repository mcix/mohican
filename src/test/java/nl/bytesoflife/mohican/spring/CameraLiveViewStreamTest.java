package nl.bytesoflife.mohican.spring;

import nl.bytesoflife.inspector.CanonDriverWrapperInterface;
import nl.bytesoflife.inspector.CanonLiveViewSource;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The live view stream through a real Tomcat with Mohican's own MVC
 * configuration. Tomcat's default async timeout is 30 s and cut every stream
 * 30 s after it started; here that default is one second, so a stream that
 * outlives it shows that the stream has no timeout of its own.
 */
class CameraLiveViewStreamTest {

    static final long CONTAINER_TIMEOUT_MS = 1000;

    static final AtomicInteger acquired = new AtomicInteger();
    static final AtomicInteger released = new AtomicInteger();
    static final AtomicBoolean cameraFails = new AtomicBoolean();

    @Configuration
    @EnableWebMvc
    static class Web {
        @Bean
        WebMvcConfigurer mohicanMvc() {
            return new SpringWebSecurity().corsConfigurer();
        }

        @Bean
        CameraLiveViewController liveView() {
            final byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
            final Object camera = Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{CanonDriverWrapperInterface.class, CanonLiveViewSource.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "acquireLiveView":
                                if (cameraFails.get()) {
                                    throw new IllegalStateException("no camera");
                                }
                                acquired.incrementAndGet();
                                return null;
                            case "releaseLiveView":
                                released.incrementAndGet();
                                return null;
                            case "nextLiveViewFrame":
                                return jpeg;
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });
            return new CameraLiveViewController((CanonDriverWrapperInterface) camera);
        }
    }

    @TempDir
    File base;
    Tomcat tomcat;
    AnnotationConfigWebApplicationContext spring;
    String url;

    @BeforeEach
    void start() throws Exception {
        acquired.set(0);
        released.set(0);
        cameraFails.set(false);
        tomcat = new Tomcat();
        tomcat.setBaseDir(base.getAbsolutePath());
        final Connector connector = new Connector();
        connector.setPort(0);
        connector.setAsyncTimeout(CONTAINER_TIMEOUT_MS);
        tomcat.setConnector(connector);
        final Context context = tomcat.addContext("", base.getAbsolutePath());
        spring = new AnnotationConfigWebApplicationContext();
        spring.register(Web.class);
        Tomcat.addServlet(context, "mvc", new DispatcherServlet(spring)).setAsyncSupported(true);
        context.addServletMappingDecoded("/", "mvc");
        tomcat.start();
        url = "http://localhost:" + connector.getLocalPort() + "/api/camera/liveview.mjpg";
    }

    @AfterEach
    void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    @Test
    void theStreamOutlivesTheContainersAsyncTimeout() throws Exception {
        final HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setReadTimeout(2000);
        assertEquals(200, http.getResponseCode());
        assertTrue(http.getContentType().startsWith("multipart/x-mixed-replace"));
        final InputStream in = http.getInputStream();
        final byte[] buffer = new byte[4096];
        // Tomcat looks for timed-out async requests once a second, so three
        // timeouts' worth of frames leaves no doubt.
        final long until = System.currentTimeMillis() + 3 * CONTAINER_TIMEOUT_MS + 1500;
        long bytes = 0;
        while (System.currentTimeMillis() < until) {
            final int n = in.read(buffer); // a cut stream ends here (-1) or stalls (read timeout)
            assertTrue(n > 0, "the stream ended after " + bytes + " bytes");
            bytes += n;
        }
        assertEquals(1, acquired.get());
        assertEquals(0, released.get());

        // The viewer leaves: the session is given back, once.
        in.close();
        http.disconnect();
        final long patience = System.currentTimeMillis() + 5000;
        while (released.get() == 0 && System.currentTimeMillis() < patience) {
            Thread.sleep(20);
        }
        Thread.sleep(300);
        assertEquals(1, released.get());
        assertEquals(1, acquired.get());
    }

    @Test
    void aCameraThatWillNotStartAnswers503AndHoldsNoSession() throws Exception {
        cameraFails.set(true);
        final HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setReadTimeout(5000);
        assertEquals(503, http.getResponseCode());
        assertEquals(0, acquired.get());
        assertEquals(0, released.get());
    }
}
