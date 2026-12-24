-- Tells the switch to read the routes again. docs/design.md section 26.

-- Without a payload: the notification is only a hint. It is delivered after the commit, so whoever
-- reads the table then sees the change.
CREATE FUNCTION notify_route_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  NOTIFY route_changed;
  RETURN NULL;
END;
$$;

CREATE TRIGGER route_changed
  AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON route
  FOR EACH STATEMENT EXECUTE FUNCTION notify_route_changed();
