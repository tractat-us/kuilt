# Module kuilt-wire-dump

The program behind `updateWireFormats` and `checkWireFormats`. It is not published.

Each kuilt module with a wire or a stored format has a committed file, `<module>/api/wire/<module>.wire`. It
lists the module's `@Serializable` types and hand-written serializers: their fields, which of these are
optional, and their enum values. The program reads them from the compiled classes, so nobody keeps a list.

`verifyWireFormats` compares these files, and the golden vectors that a `// wire vectors: <name>` line registers, with
those of each release from the floor on.
