package app.verirun.controller;

import app.verirun.dto.UserDTO;
import app.verirun.entity.Role;
import app.verirun.entity.User;
import app.verirun.security.UserDetailsImpl;
import app.verirun.service.UserService;
import app.verirun.util.TokenUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResultAssert;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@WebMvcTest(AuthController.class)
class AuthControllerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private MockMvcTester mockMvcTester;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private AuthenticationManager authenticationManager;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private TokenUtil tokenUtil;

    @Test
    void register_shouldReturn201CreatedWhenEmailIsNew() throws Exception {
        UserDTO dto = new UserDTO("new@verirun.com", "securePassword123");
        when(userService.findByEmail(dto.email())).thenReturn(Optional.empty());

        MvcTestResultAssert result = assertThat(mockMvcTester.post().uri("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(dto)));

        result.hasStatus(HttpStatus.CREATED);
        result.bodyText().isEqualTo("Registration successful. Please verify your email.");

        verify(userService).register(dto);
    }

    @Test
    void register_shouldReturn400BadRequestWhenEmailAlreadyExists() throws Exception {
        UserDTO dto = new UserDTO("existing@verirun.com", "password123");
        User existingUser = new User("existing@verirun.com");
        when(userService.findByEmail(dto.email())).thenReturn(Optional.of(existingUser));

        MvcTestResultAssert result = assertThat(mockMvcTester.post().uri("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(dto)));

        result.hasStatus(HttpStatus.BAD_REQUEST);
        result.bodyText().isEqualTo("Email already registered!");

        verify(userService, never()).register(any(UserDTO.class));
    }

    @Test
    void login_shouldSetJwtCookieWhenCredentialsAreValid() throws Exception {
        UserDTO dto = new UserDTO("user@verirun.com", "password123");

        Role role = new Role();
        role.setName("REGISTERED_USER");

        UserDetailsImpl userDetails = new UserDetailsImpl(UUID.randomUUID(), "user@verirun.com", "password", role);
        Authentication authentication = new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class))).thenReturn(authentication);

        ResponseCookie cookie = ResponseCookie.from("jwt", "dummy-token-value").httpOnly(true).build();
        when(tokenUtil.getCookie(userDetails)).thenReturn(cookie);

        MvcTestResultAssert result = assertThat(mockMvcTester.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(dto)));

        result.hasStatus(HttpStatus.OK);
        result.satisfies(mvcResult -> {
            Cookie jwtCookie = mvcResult.getResponse().getCookie("jwt");
            assertThat(jwtCookie).isNotNull();
            assertThat(jwtCookie.getValue()).isEqualTo("dummy-token-value");
            assertThat(jwtCookie.isHttpOnly()).isTrue();
        });

        ArgumentCaptor<UsernamePasswordAuthenticationToken> authenticationCaptor = ArgumentCaptor.forClass(UsernamePasswordAuthenticationToken.class);
        verify(authenticationManager).authenticate(authenticationCaptor.capture());
        assertThat(authenticationCaptor.getValue().getPrincipal()).isEqualTo(dto.email());
        assertThat(authenticationCaptor.getValue().getCredentials()).isEqualTo(dto.password());
    }
}
