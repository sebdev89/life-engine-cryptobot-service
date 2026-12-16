package io.lifeengine.cryptobot.api.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lifeengine.cryptobot.application.research.ResearchService;
import io.lifeengine.cryptobot.security.CryptobotPrincipal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import reactor.core.publisher.Mono;

class ResearchControllerTest {

    private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-000000000030");
    private final ResearchService service = Mockito.mock(ResearchService.class);
    private final ResearchController controller = new ResearchController(service);

    @Test
    @DisplayName("CRYPTO-30: the author is the user of the token; a requestedBy sent in the body is ignored")
    void authorComesFromTheToken() throws Exception {
        Mockito.when(service.run(any(), any())).thenReturn(Mono.empty());
        ResearchService.Request body = new ObjectMapper().registerModule(new JavaTimeModule())
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .readValue("{\"requestedBy\":\"00000000-0000-4000-8000-0000000000ff\"}", ResearchService.Request.class);
        controller.run(body, new CryptobotPrincipal(USER, "op@example.com", "ADMIN", List.of(), "t")).block();
        Mockito.verify(service).run(body, USER);
    }

    @Test
    @DisplayName("CRYPTO-30: without an identified user the study does not run")
    void anonymousIsRefused() {
        assertThatThrownBy(() -> controller.run(null, null).block()).isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        assertThatThrownBy(() -> controller.run(null, new CryptobotPrincipal(null, "x", null, List.of(), "t")).block())
                .isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        Mockito.verifyNoInteractions(service);
        assertThat(controller.anonymous(new AuthenticationCredentialsNotFoundException("x")).getStatusCode().value()).isEqualTo(401);
    }
}
