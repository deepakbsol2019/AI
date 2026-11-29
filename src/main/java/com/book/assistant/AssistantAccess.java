package com.book.assistant;

import com.book.user.security.UserPrincipal;
import com.book.user.service.AuthorizationService;
import com.book.user.service.SessionService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AssistantAccess {
    private final SessionService sessions;
    private final AuthorizationService authorization;
    private final JdbcTemplate jdbc;
    public AssistantAccess(SessionService sessions, AuthorizationService authorization, JdbcTemplate jdbc) {
        this.sessions = sessions; this.authorization = authorization; this.jdbc = jdbc;
    }
    public UserPrincipal require(UserPrincipal actor) {
        if (actor == null) throw denied();
        actor = sessions.validate(actor);
        permission(actor, "ASSISTANT.USE"); return actor;
    }
    public boolean allowed(UserPrincipal actor, String code) {
        if (code == null || code.isBlank()) return false;
        var ids = jdbc.queryForList("SELECT permission_id FROM permissions WHERE permission_code=? AND is_active=TRUE", Long.class, code);
        return ids.size() == 1 && authorization.effectivePermissions(actor).contains(ids.getFirst());
    }
    public void permission(UserPrincipal actor, String code) { if (!allowed(actor, code)) throw denied(); }
    public void manage(UserPrincipal actor) {
        require(actor); permission(actor, "ASSISTANT.MANAGE");
        if (!authorization.isSuperUser(actor)) throw denied();
    }
    public void action(UserPrincipal actor, AssistantModels.Action action) {
        require(actor); permission(actor, action.permissionKey());
        authorization.authorize(actor, "GET", "VIEW_PDF".equals(action.actionKey()) ? "/api/read/book" : "/api/search/books");
    }
    public void resource(UserPrincipal actor, long bookId) {
        require(actor); authorization.authorize(actor, "GET", "/api/search/books");
        if (bookId <= 0 || jdbc.queryForObject("SELECT COUNT(*) FROM pdf_file_details WHERE book_id=? AND tenant_id=?", Long.class, bookId, actor.tenantId()) != 1)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "The selected book is unavailable in your workspace.");
    }
    static ResponseStatusException denied() { return new ResponseStatusException(HttpStatus.FORBIDDEN, "Assistant access or the required action/resource permission is unavailable."); }
}
