# Changelog

## plugin 0.1.1 - 2026-12-16
Corrections issues du premier test réel (Horizon 37, Proxmox VE 8.4).
- SCV : les plugins ne lisent que les alias préfixés `_oia_` ; message d'erreur explicite avec la commande à taper.
- Moniteur de stockage : aucun stockage visible = Down (privilège `Datastore.Audit` manquant) au lieu d'un faux Up à 0 %.
- Construction : un seul `.kar` produit (`opennms-proxmox-plugin-x.y.z.kar`).
- CI : workflow du plugin lancé sur les pushes de branche ; matrice Python 3.12/3.13 sur GitHub.
- Documentation du plugin regroupée dans `opennms-plugin/docs/` : mode d'emploi (FR), dépannage (FR), référence (EN).

## plugin 0.1.0 - 2026-12-16
- Plugin OpenNMS natif (`opennms-plugin/`, OIA 2.0.1, Horizon 37) : fournisseur `requisition://proxmox`, exécutable sur Minion, token lu dans le SCV.
- Garde-fous dans le plugin : une erreur d'API, un résultat vide ou une chute brutale font échouer l'import au lieu de supprimer des nœuds ; dernière IP connue reprise de la requisition déployée.
- Moniteurs de santé : Proxmox-API, -Quorum, -HA, -Storage, -Backup, -Replication, -Ceph, -Node, -ZFS, avec leur paquet de polling intégré.
- `pve-create-token.sh` : ajout du privilège `Datastore.Audit` (moniteur de stockage).
- CI : construction du `.kar` sur GitHub Actions et GitLab CI.

## 1.0.0 - 2026-12-16
- Mode `rest` par défaut : envoi de la requisition par l'API REST, puis import.
- Garde-fou `max_removal_pct` (et option `--force`) contre les suppressions massives.
- Conservation de la dernière IP connue quand l'agent ne renvoie plus d'adresse.
- `--init-foreign-source` : foreign source avec détecteurs adaptés et politique qui écarte les IP découvertes.
- Timer systemd (cron en repli), `install.sh --init`, `uninstall.sh`.
- `scripts/pve-create-token.sh` : rôle lecture seule adapté à PVE 7/8/9.
- `scripts/pve-tag-vms.sh` : tags sans écraser les tags existants, activation du guest agent.
- Tests unitaires et d'intégration, CI GitHub Actions et GitLab CI.

## 0.x
- Première version : génération de la requisition et import `file://` par Provisiond.
