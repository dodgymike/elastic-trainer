# Test helper: reads a directory's Terraform source, for configurations that mocks cannot plan.
variable "dir" {
  type = string
}

locals {
  text = join("\n", [for f in sort(fileset(var.dir, "*.tf")) : file("${var.dir}/${f}")])
  code = replace(local.text, "/(?m)^\\s*(#|//).*$/", "")

  block = "(?ms)^([a-z][^\\n{]*?) \\{[ \\t]*$(.*?)^\\}"
}

# Top-level blocks by header (quotes removed), each body with its white space collapsed.
output "blocks" {
  value = { for m in regexall(local.block, local.code) : replace(m[0], "\"", "") => trimspace(replace(m[1], "/\\s+/", " ")) }
}

# Whatever is not inside such a block.
output "rest" {
  value = trimspace(replace(local.code, "/${local.block}/", ""))
}

output "json_files" {
  value = length(fileset(var.dir, "*.tf.json"))
}
