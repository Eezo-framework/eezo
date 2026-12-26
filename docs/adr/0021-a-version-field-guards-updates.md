# A version field guards updates

**Status:** accepted

A model opts into optimistic locking with one field of type `Version`. A successful update
matches the submitted version and writes its successor. A missing row and a stale version
both make the store return `false`, leaving the route to distinguish them on the failure path.
The persistence and HTTP layers share the type through `core`.

## Considered options

**A field named `version`.** Rejected because a name can already belong to an ordinary field.
The type makes the choice explicit and permits a different field name. More than one `Version`
field is refused because there would be no single expected version for an update.

**A separate store outcome for a conflict.** Rejected because it would change the five operation
store seam for every model. A failed update can be followed by a lookup to distinguish a stale
row from a missing row.

**412 for a stale version.** Rejected in favour of 409 because a version may arrive in the body
or a form as well as in `If-Match`. One conflict response describes the same stale edit across
those paths.

**Require a reload before saving a stale form.** Rejected because it would discard the submitted
values. The conflict page preserves them and supplies the latest version. A second save is an
intentional overwrite, still checked against that latest version.

**Track column defaults in schema comparison.** Rejected for now because introspection and
comparison do not otherwise model defaults. A new version column gets `default 1` so existing
rows can receive it, but introspection and the differ ignore defaults.

## Consequences

An API returns 409 through `Conflict`, while a form returns a 409 page with the submitted values.
An application using a live component handles a failed update in its own state and can offer a
reload or an overwrite.
