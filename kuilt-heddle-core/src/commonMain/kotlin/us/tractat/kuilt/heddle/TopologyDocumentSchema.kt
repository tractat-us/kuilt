package us.tractat.kuilt.heddle

/**
 * The text of `kuilt-heddle-core/schema/topology-document.schema.json`, which is what
 * [TopologyDocument.JSON_SCHEMA] returns.
 *
 * Embedded because commonMain cannot read a resource on every target. Edit the JSON file, then paste
 * it here whole: `TopologyDocumentSchemaFileTest` (jvmTest) fails while the two differ, and
 * `TopologyDocumentSchemaTest` fails while this copy and the model disagree.
 */
internal const val TOPOLOGY_DOCUMENT_JSON_SCHEMA: String = $$"""{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "title": "heddle TopologyDocument",
  "description": "A heddle fair-share tree as an admin writes it. The shape is the strict decoder's: every key below and no other. Values are checked later, by Topology.from, which reports each problem at its address.",
  "type": "object",
  "properties": {
    "root": {
      "description": "The name of the group at the top of the tree.",
      "type": "string"
    },
    "children": {
      "description": "The root's children, in the order written.",
      "type": "array",
      "items": { "$ref": "#/definitions/Node" }
    }
  },
  "required": ["root", "children"],
  "additionalProperties": false,
  "definitions": {
    "Node": {
      "description": "A child of a group: a group of further children, or a lane that work is charged to.",
      "oneOf": [
        { "$ref": "#/definitions/Group" },
        { "$ref": "#/definitions/Lane" }
      ]
    },
    "Group": {
      "description": "A group of children that share its slice between them.",
      "type": "object",
      "properties": {
        "type": { "const": "group" },
        "name": {
          "description": "The group's name, unique among its siblings.",
          "type": "string"
        },
        "weight": {
          "description": "The group's share relative to its siblings, as text: \"3\" or \"3/2\". Quote it, in YAML too.",
          "type": "string"
        },
        "children": {
          "description": "The group's children, in the order written.",
          "type": "array",
          "items": { "$ref": "#/definitions/Node" }
        },
        "template": {
          "description": "What each child the app attaches while running gets; null or absent when the group has only the children written here.",
          "oneOf": [
            { "$ref": "#/definitions/ChildTemplate" },
            { "type": "null" }
          ]
        },
        "maxConcurrent": {
          "description": "The most leases open beneath the group at once, over all its children together; null or absent for no ceiling.",
          "type": ["integer", "null"]
        },
        "appSettings": {
          "description": "The app's own settings for this group, which heddle stores and never reads.",
          "type": "object",
          "additionalProperties": { "type": "string" }
        }
      },
      "required": ["type", "name"],
      "additionalProperties": false
    },
    "ChildTemplate": {
      "description": "A group's template for the children the app attaches while running.",
      "type": "object",
      "properties": {
        "weight": {
          "description": "Each attached child's share, as text: \"3\" or \"3/2\". Quote it, in YAML too.",
          "type": "string"
        },
        "maxConcurrent": {
          "description": "The ceiling on each attached child, not on all of them together; null or absent for none.",
          "type": ["integer", "null"]
        },
        "template": {
          "description": "What each child attached beneath an attached child gets; null or absent when every attached child is a leaf.",
          "oneOf": [
            { "$ref": "#/definitions/ChildTemplate" },
            { "type": "null" }
          ]
        },
        "appSettings": {
          "description": "The app's own settings for each child attached at this level, which heddle stores and never reads.",
          "type": "object",
          "additionalProperties": { "type": "string" }
        }
      },
      "additionalProperties": false
    },
    "Lane": {
      "description": "A leaf of the tree: work is charged here.",
      "type": "object",
      "properties": {
        "type": { "const": "lane" },
        "name": {
          "description": "The lane's name, unique among its siblings.",
          "type": "string"
        },
        "weight": {
          "description": "The lane's share relative to its siblings, as text: \"3\" or \"3/2\". Quote it, in YAML too.",
          "type": "string"
        },
        "maxConcurrent": {
          "description": "The lane's ceiling on open leases; null or absent for none.",
          "type": ["integer", "null"]
        },
        "appSettings": {
          "description": "The app's own settings for this lane, which heddle stores and never reads.",
          "type": "object",
          "additionalProperties": { "type": "string" }
        }
      },
      "required": ["type", "name"],
      "additionalProperties": false
    }
  }
}
"""
