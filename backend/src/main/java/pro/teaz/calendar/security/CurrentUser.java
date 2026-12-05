package pro.teaz.calendar.security;

import java.util.regex.Pattern;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import pro.teaz.calendar.CalendarProperties;

/**
 * Whose calendar a request is about: the Keycloak user id (JWT "sub") in prod.
 * Without the prod profile there's no login (MockSecurityConfig), so there's
 * one fixed local user.
 *
 * <p>Also which app is asking: every Teaz app has its own Keycloak client,
 * named in the token's "azp" claim. Calendar's own client is the user
 * themselves; any other is another app acting for them.
 */
@Component
public class CurrentUser {

	public static final String LOCAL_USER = "local-dev-user";
	/** For a token without a usable "azp": an app, but none that owns anything. */
	static final String UNKNOWN_APP = "unknown";
	private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9._-]{1,100}");

	private final CalendarProperties properties;

	CurrentUser(CalendarProperties properties) {
		this.properties = properties;
	}

	public String id() {
		Authentication auth = SecurityContextHolder.getContext().getAuthentication();
		if (auth instanceof JwtAuthenticationToken jwt) return jwt.getToken().getSubject();
		return LOCAL_USER;
	}

	/**
	 * The other Teaz app making this request (its Keycloak client id), or null
	 * when it's Calendar itself, i.e. the user. Without a login (local dev)
	 * always the user.
	 */
	public String app() {
		Authentication auth = SecurityContextHolder.getContext().getAuthentication();
		if (!(auth instanceof JwtAuthenticationToken jwt)) return null;
		String client = jwt.getToken().getClaimAsString("azp");
		if (properties.clientId().equals(client)) return null;
		return client != null && CLIENT_ID.matcher(client).matches() ? client : UNKNOWN_APP;
	}
}
