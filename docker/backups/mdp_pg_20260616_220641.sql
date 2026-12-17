--
-- PostgreSQL database dump
--

\restrict Ihino30PgnXbQ90yyKfvud4trXHG3IacaUzUrRPQtfbrsO9oqSkMGp21lttS9tu

-- Dumped from database version 16.14
-- Dumped by pg_dump version 16.14

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Data for Name: mdp_audit_log; Type: TABLE DATA; Schema: public; Owner: ontomind
--



--
-- Data for Name: mdp_notebook; Type: TABLE DATA; Schema: public; Owner: ontomind
--

INSERT INTO public.mdp_notebook (id, tenant_id, name, description, jupyter_path, default_datasource_id, polaris_catalog_ref, status, created_by, created_at, updated_at) VALUES ('f0457d9458534cc8bd7fca4a8fd129a6', 'default', '世界杯数据加工1', '', 'work/世界杯数据加工1.ipynb', NULL, NULL, 'draft', NULL, '2026-06-16 13:30:04.728705', '2026-06-16 13:30:04.728705');


--
-- Data for Name: mdp_notebook_model_config; Type: TABLE DATA; Schema: public; Owner: ontomind
--



--
-- Data for Name: mdp_polaris_sync_log; Type: TABLE DATA; Schema: public; Owner: ontomind
--

INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (111, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:erm_rating_sum', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.erm_rating_sum', '2026-06-16 14:06:08.125488');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (112, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:ipo_detail', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.ipo_detail', '2026-06-16 14:06:08.186032');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (113, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:park_company', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.park_company', '2026-06-16 14:06:08.251534');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (114, 'datasource', '96b1269c-cbc1-43d1-8595-32bdb068d4aa:phase_daily', 'ontomind.datasource_96b1269c-cbc1-43d1-8595-32bdb068d4aa.phase_daily', '2026-06-16 14:06:10.148077');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (115, 'datasource', '96b1269c-cbc1-43d1-8595-32bdb068d4aa:phase_monthly', 'ontomind.datasource_96b1269c-cbc1-43d1-8595-32bdb068d4aa.phase_monthly', '2026-06-16 14:06:10.206502');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (116, 'datasource', '96b1269c-cbc1-43d1-8595-32bdb068d4aa:transformer_daily', 'ontomind.datasource_96b1269c-cbc1-43d1-8595-32bdb068d4aa.transformer_daily', '2026-06-16 14:06:10.337812');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (117, 'datasource', '96b1269c-cbc1-43d1-8595-32bdb068d4aa:transformer_monthly', 'ontomind.datasource_96b1269c-cbc1-43d1-8595-32bdb068d4aa.transformer_monthly', '2026-06-16 14:06:10.40223');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (86, 'datasource', '96b1269c-cbc1-43d1-8595-32bdb068d4aa:user_info', 'ontomind.datasource_96b1269c-cbc1-43d1-8595-32bdb068d4aa.user_info', '2026-06-16 14:06:10.445856');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (1, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:city_major_project', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.city_major_project', '2026-06-16 14:06:07.751266');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (2, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:csrc_company', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.csrc_company', '2026-06-16 14:06:07.820761');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (3, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:ipo_company', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.ipo_company', '2026-06-16 14:06:07.88399');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (4, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:land_auction', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.land_auction', '2026-06-16 14:06:07.94104');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (5, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:project_bidding', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.project_bidding', '2026-06-16 14:06:07.992119');
INSERT INTO public.mdp_polaris_sync_log (id, source_type, source_id, polaris_ref, last_synced_at) VALUES (110, 'datasource', 'd5594a45-7325-4e70-8579-beab54ce1760:cross_border_settlement', 'ontomind.datasource_d5594a45-7325-4e70-8579-beab54ce1760.cross_border_settlement', '2026-06-16 14:06:08.041188');


--
-- Data for Name: mdp_ray_job; Type: TABLE DATA; Schema: public; Owner: ontomind
--

INSERT INTO public.mdp_ray_job (id, tenant_id, name, job_type, notebook_id, parameters_json, config_json, status, progress, result_json, error_message, ray_job_id, schedule_cron, schedule_enabled, started_at, completed_at, created_by, created_at, updated_at) VALUES ('39703b1a-49f', 'default', '世界杯数据加工作业1', 'NOTEBOOK_SCHEDULE', '0ecfe6bedb8544f99ba804af6fa3c130', NULL, NULL, 'pending', 0, NULL, NULL, NULL, '0 9', true, NULL, NULL, 'system', '2026-06-16 13:01:09.059486', '2026-06-16 13:01:09.059486');


--
-- Name: mdp_audit_log_id_seq; Type: SEQUENCE SET; Schema: public; Owner: ontomind
--

SELECT pg_catalog.setval('public.mdp_audit_log_id_seq', 1, false);


--
-- Name: mdp_polaris_sync_log_id_seq; Type: SEQUENCE SET; Schema: public; Owner: ontomind
--

SELECT pg_catalog.setval('public.mdp_polaris_sync_log_id_seq', 314, true);


--
-- PostgreSQL database dump complete
--

\unrestrict Ihino30PgnXbQ90yyKfvud4trXHG3IacaUzUrRPQtfbrsO9oqSkMGp21lttS9tu

