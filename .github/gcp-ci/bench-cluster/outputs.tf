# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

output "project_id" {
  value = var.project_id
}

output "zone" {
  value = var.zone
}

output "load_name" {
  value = google_compute_instance.load.name
}

output "load_ip" {
  value = google_compute_instance.load.network_interface[0].network_ip
}

output "store_name" {
  value = google_compute_instance.store.name
}

output "store_ip" {
  value = google_compute_instance.store.network_interface[0].network_ip
}

output "bus_name" {
  value = var.enable_bus ? google_compute_instance.bus[0].name : ""
}

output "bus_ip" {
  value = var.enable_bus ? google_compute_instance.bus[0].network_interface[0].network_ip : ""
}

output "app_names" {
  value = [for vm in google_compute_instance.app : vm.name]
}

output "app_ips" {
  value = [for vm in google_compute_instance.app : vm.network_interface[0].network_ip]
}
