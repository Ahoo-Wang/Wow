# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

output "project_id" {
  value = var.project_id
}

output "zone" {
  value = var.zone
}

output "bench_phase" {
  value = var.bench_phase
}

output "store_disk_mode" {
  value = var.store_disk_mode
}

output "load_name" {
  value = google_compute_instance.load.name
}

output "load_ip" {
  value = google_compute_instance.load.network_interface[0].network_ip
}

output "load_machine_type" {
  value = var.load_machine_type
}

output "app_names" {
  value = [for vm in google_compute_instance.app : vm.name]
}

output "app_ips" {
  value = [for vm in google_compute_instance.app : vm.network_interface[0].network_ip]
}

output "app_machine_type" {
  value = var.app_machine_type
}

# Backward-compatible singular outputs (store-1) alongside list outputs.
output "store_name" {
  value = google_compute_instance.store[0].name
}

output "store_ip" {
  value = google_compute_instance.store[0].network_interface[0].network_ip
}

output "store_names" {
  value = [for vm in google_compute_instance.store : vm.name]
}

output "store_ips" {
  value = [for vm in google_compute_instance.store : vm.network_interface[0].network_ip]
}

output "store_machine_type" {
  value = var.store_machine_type
}

# Backward-compatible singular outputs (bus-1) alongside list outputs.
output "bus_name" {
  value = local.effective_bus_node_count > 0 ? google_compute_instance.bus[0].name : ""
}

output "bus_ip" {
  value = local.effective_bus_node_count > 0 ? google_compute_instance.bus[0].network_interface[0].network_ip : ""
}

output "bus_names" {
  value = [for vm in google_compute_instance.bus : vm.name]
}

output "bus_ips" {
  value = [for vm in google_compute_instance.bus : vm.network_interface[0].network_ip]
}

output "bus_machine_type" {
  value = var.bus_machine_type
}

output "aux_name" {
  value = var.enable_aux ? google_compute_instance.aux[0].name : ""
}

output "aux_ip" {
  value = var.enable_aux ? google_compute_instance.aux[0].network_interface[0].network_ip : ""
}

output "aux_machine_type" {
  value = var.aux_machine_type
}
