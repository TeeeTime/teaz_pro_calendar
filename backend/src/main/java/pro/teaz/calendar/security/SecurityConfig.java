package pro.teaz.calendar.security;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import pro.teaz.calendar.CalendarProperties;

/**
 * Production security: every request needs a valid Keycloak access token
 * (Bearer JWT) issued by the realm configured in application-prod.properties.
 * No role needed: every Teaz user may use Calendar. {@code /api/events/today}
 * (the Portal tile) and {@code /api/entries/**} (adding, changing and deleting
 * events) and {@code /api/calendars/**} (the apps' own calendars) are also usable cross-origin from the apps in
 * {@code calendar.cors.allowed-origins}, with the same rules. Which app asks
 * comes from the token, not the origin (see CurrentUser#app).
 */
@Configuration
@Profile("prod")
public class SecurityConfig {

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
		http
			.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
			.oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
			.cors(Customizer.withDefaults())
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(csrf -> csrf.disable());
		return http.build();
	}

	/** Picked up by {@code .cors()} above. Only these endpoints are shared with other apps. */
	@Bean
	CorsConfigurationSource corsConfigurationSource(CalendarProperties properties) {
		CorsConfiguration tile = new CorsConfiguration();
		tile.setAllowedOrigins(properties.cors().allowedOrigins());
		tile.setAllowedMethods(List.of("GET"));
		tile.setAllowedHeaders(List.of("Authorization"));

		CorsConfiguration entries = new CorsConfiguration();
		entries.setAllowedOrigins(properties.cors().allowedOrigins());
		entries.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE"));
		entries.setAllowedHeaders(List.of("Authorization", "Content-Type"));

		CorsConfiguration calendars = new CorsConfiguration();
		calendars.setAllowedOrigins(properties.cors().allowedOrigins());
		calendars.setAllowedMethods(List.of("GET", "PUT"));
		calendars.setAllowedHeaders(List.of("Authorization", "Content-Type"));

		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/api/events/today", tile);
		source.registerCorsConfiguration("/api/entries/**", entries);
		source.registerCorsConfiguration("/api/calendars/**", calendars);
		return source;
	}
}
