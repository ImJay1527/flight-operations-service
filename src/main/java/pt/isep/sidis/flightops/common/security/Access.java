package pt.isep.sidis.flightops.common.security;

/**
 * Who may do what, for {@code @PreAuthorize}. ADMIN, FLIGHT_PLANNER and AUDITOR come from Keycloak (Assignment 3,
 * WP4); ATCC and BACKOFFICE_OPERATOR are the roles of the sample users, used when it runs without Keycloak.
 */
public final class Access {

    /** Schedules, cancels, completes flights and changes their estimates. */
    public static final String PLAN_FLIGHTS = "hasAnyRole('ADMIN', 'FLIGHT_PLANNER', 'ATCC')";
    /** Reads flights and reports; the auditor reads everything and changes nothing. */
    public static final String READ_FLIGHTS = "hasAnyRole('ADMIN', 'FLIGHT_PLANNER', 'AUDITOR', 'ATCC')";
    /** The departures board and the state of the cluster. */
    public static final String READ_OPERATIONS =
            "hasAnyRole('ADMIN', 'FLIGHT_PLANNER', 'AUDITOR', 'ATCC', 'BACKOFFICE_OPERATOR')";

    private Access() {
    }
}
