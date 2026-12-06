package us.tractat.kuilt.heddle

/**
 * [AllocatorScheduleOracleTest]'s recorded trace: what [AllocatorScheduleOracleTest.trace] answered for
 * each seed, one string per seed. Written by `AllocatorOracleRecorder`, never by hand; the PR that last
 * changed it says which engine it records.
 */
internal val ALLOCATOR_SCHEDULE_ORACLE_TRACE: List<String> = listOf(
    """
0 toggle p/g1>p/g1/l0 mem=8c132552e765 led=761e572122b1
1 schedule p/g1 nothing mem=c8aa2b1fce6f led=761e572122b1
2 born p/g1>p/g1/l7 true mem=c8aa2b1fce6f led=24ba38ae6741
3 close p/g0>p/g0/l4 true mem=c8aa2b1fce6f led=d9d61c16e3cd
4 schedule p/g1 nothing mem=69aa272e7144 led=d9d61c16e3cd
5 schedule p/g0 nothing mem=7df569d68692 led=d9d61c16e3cd
6 toggle p/g1>p/g1/l7 mem=7df569d68692 led=d9d61c16e3cd
7 schedule p/g0 nothing mem=7df569d68692 led=d9d61c16e3cd
8 release p/g1>p/g1/l0 false mem=7df569d68692 led=d9d61c16e3cd
9 schedule p/g0 nothing mem=7df569d68692 led=d9d61c16e3cd
10 schedule p/g1 nothing mem=f5e3b4e111d8 led=d9d61c16e3cd
11 schedule p nothing mem=444f7ce6fee9 led=d9d61c16e3cd
12 mint true mem=444f7ce6fee9 led=d9d61c16e3cd
13 schedule p/g1 nothing mem=444f7ce6fee9 led=d9d61c16e3cd
14 close p/g0>p/g0/l1 true mem=444f7ce6fee9 led=d1457a3b18e6
15 toggle p/g1>p/g1/l7 mem=444f7ce6fee9 led=d1457a3b18e6
16 schedule p delegated 1 mem=396ea4828a35 led=ef43c5efdc85
17 born p/g0>p/g0/l8 true mem=396ea4828a35 led=d2e11e581fd9
18 toggle p/g0>p/g0/l5 mem=396ea4828a35 led=d2e11e581fd9
19 schedule p/g0 nothing mem=947271f67f9a led=d2e11e581fd9
20 mint true mem=947271f67f9a led=d2e11e581fd9
21 release p/g1>p/g1/l7 false mem=947271f67f9a led=d2e11e581fd9
22 restart mem=947271f67f9a led=d2e11e581fd9
23 schedule p/g0 nothing mem=947271f67f9a led=d2e11e581fd9
24 restart mem=947271f67f9a led=d2e11e581fd9
25 toggle p/g1>p/g1/l7 mem=947271f67f9a led=d2e11e581fd9
26 schedule p delegated 2 mem=e03c6c3ceca0 led=67008ee350d2
27 schedule p/g0 nothing mem=e03c6c3ceca0 led=67008ee350d2
28 schedule p nothing mem=e03c6c3ceca0 led=67008ee350d2
29 schedule p/g0 nothing mem=e03c6c3ceca0 led=67008ee350d2
30 restart mem=e03c6c3ceca0 led=67008ee350d2
31 schedule p/g0 nothing mem=e03c6c3ceca0 led=67008ee350d2
32 toggle p/g0>p/g0/l8 mem=e03c6c3ceca0 led=67008ee350d2
33 schedule p/g1 delegated 2 mem=189c92a92a3b led=6de2066c3911
34 close p/g0>p/g0/l1 true mem=189c92a92a3b led=6de2066c3911
35 toggle p/g0>p/g0/l6 mem=189c92a92a3b led=6de2066c3911
36 spend p/g1>p/g1/l3 false mem=189c92a92a3b led=6de2066c3911
37 schedule p nothing mem=189c92a92a3b led=6de2066c3911
38 mint true mem=189c92a92a3b led=6de2066c3911
39 close p/g0>p/g0/l4 true mem=189c92a92a3b led=6de2066c3911
40 born p/g1>p/g1/l9 true mem=189c92a92a3b led=c4fd9c909e15
41 schedule p/g0 delegated 2 mem=5e4e1987e0bb led=3d988d4acf7c
42 release p/g0>p/g0/l8 true mem=5e4e1987e0bb led=3d988d4acf7c
43 born p/g0>p/g0/l10 true mem=5e4e1987e0bb led=20d37d97f3e4
44 mint true mem=5e4e1987e0bb led=20d37d97f3e4
45 restart mem=5e4e1987e0bb led=20d37d97f3e4
46 mint true mem=5e4e1987e0bb led=20d37d97f3e4
47 schedule p/g0 delegated 1 mem=a497f583e41d led=4c09622b63d2
48 toggle p>p/g1 mem=a497f583e41d led=4c09622b63d2
49 mint true mem=a497f583e41d led=4c09622b63d2
50 schedule p/g1 nothing mem=5505b216ce56 led=4c09622b63d2
51 schedule p/g1 nothing mem=5505b216ce56 led=4c09622b63d2
52 toggle p/g0>p/g0/l2 mem=5505b216ce56 led=4c09622b63d2
53 schedule p delegated 9 mem=03a90e2c561d led=6b27aab6501d
54 close p/g0>p/g0/l4 true mem=03a90e2c561d led=6b27aab6501d
55 born p/g0>p/g0/l11 true mem=03a90e2c561d led=f49ca9fc5e7e
56 schedule p/g1 nothing mem=03a90e2c561d led=f49ca9fc5e7e
57 schedule p/g1 nothing mem=03a90e2c561d led=f49ca9fc5e7e
58 toggle p/g0>p/g0/l1 mem=03a90e2c561d led=f49ca9fc5e7e
59 spend p/g1>p/g1/l9 false mem=03a90e2c561d led=f49ca9fc5e7e
60 born p/g1>p/g1/l12 true mem=03a90e2c561d led=a2b8f7d7a8ea
61 schedule p/g1 nothing mem=99f3b5ce18c5 led=a2b8f7d7a8ea
62 born p/g1>p/g1/l13 true mem=99f3b5ce18c5 led=878473487c02
63 spend p/g0>p/g0/l10 false mem=99f3b5ce18c5 led=878473487c02
64 schedule p/g1 nothing mem=0326e79504d2 led=878473487c02
65 schedule p/g0 delegated 14 mem=19dd182be7e4 led=b6df0c24b0b7
66 schedule p/g0 nothing mem=19dd182be7e4 led=b6df0c24b0b7
67 schedule p nothing mem=19dd182be7e4 led=b6df0c24b0b7
68 schedule p/g0 nothing mem=19dd182be7e4 led=b6df0c24b0b7
69 mint true mem=19dd182be7e4 led=b6df0c24b0b7
70 close p/g1>p/g1/l3 true mem=19dd182be7e4 led=3d62fa197b0c
71 toggle p/g0>p/g0/l5 mem=19dd182be7e4 led=3d62fa197b0c
72 born p/g1>p/g1/l14 true mem=19dd182be7e4 led=f3119988be66
73 toggle p/g1>p/g1/l3 mem=19dd182be7e4 led=f3119988be66
74 close p/g1>p/g1/l3 true mem=19dd182be7e4 led=f3119988be66
75 toggle p/g0>p/g0/l6 mem=19dd182be7e4 led=f3119988be66
76 mint true mem=19dd182be7e4 led=f3119988be66
77 close p/g1>p/g1/l3 true mem=19dd182be7e4 led=f3119988be66
78 restart mem=19dd182be7e4 led=f3119988be66
79 schedule p/g1 nothing mem=817747abcd10 led=f3119988be66
80 release p/g0>p/g0/l10 true mem=817747abcd10 led=f3119988be66
81 mint true mem=817747abcd10 led=f3119988be66
82 schedule p/g1 nothing mem=817747abcd10 led=f3119988be66
83 spend p/g0>p/g0/l5 false mem=817747abcd10 led=f3119988be66
84 schedule p/g1 nothing mem=817747abcd10 led=f3119988be66
85 schedule p/g1 nothing mem=817747abcd10 led=f3119988be66
86 schedule p/g0 delegated 3 mem=421085c7fd7b led=ae59eee1279d
87 restart mem=421085c7fd7b led=ae59eee1279d
88 schedule p/g1 nothing mem=421085c7fd7b led=ae59eee1279d
89 mint true mem=421085c7fd7b led=ae59eee1279d
90 born p/g1>p/g1/l15 true mem=421085c7fd7b led=c1f50e25aaf4
91 schedule p/g1 nothing mem=61237543dbed led=c1f50e25aaf4
92 restart mem=61237543dbed led=c1f50e25aaf4
93 toggle p/g1>p/g1/l12 mem=61237543dbed led=c1f50e25aaf4
94 schedule p/g1 nothing mem=3f84408d793a led=c1f50e25aaf4
95 toggle p/g0>p/g0/l2 mem=3f84408d793a led=c1f50e25aaf4
96 toggle p/g1>p/g1/l9 mem=3f84408d793a led=c1f50e25aaf4
97 toggle p>p/g1 mem=3f84408d793a led=c1f50e25aaf4
98 schedule p/g1 nothing mem=1bdc10beda10 led=c1f50e25aaf4
99 born p/g1>p/g1/l16 true mem=1bdc10beda10 led=1ec41f602d9a
100 born p/g1>p/g1/l17 true mem=1bdc10beda10 led=de8e319fd179
101 toggle p/g1>p/g1/l16 mem=1bdc10beda10 led=de8e319fd179
102 schedule p delegated 8 mem=1936ae5c410a led=dc3fe63ec1a4
103 mint true mem=1936ae5c410a led=dc3fe63ec1a4
104 close p/g0>p/g0/l1 true mem=1936ae5c410a led=dc3fe63ec1a4
105 close p/g0>p/g0/l6 true mem=1936ae5c410a led=a3fe680ef155
106 schedule p/g1 delegated 6 mem=234f12163a0e led=c41152338054
107 schedule p delegated 3 mem=b6901dd77397 led=e52567ad4915
108 schedule p nothing mem=b6901dd77397 led=e52567ad4915
109 schedule p/g1 nothing mem=b6901dd77397 led=e52567ad4915
110 schedule p/g0 delegated 4 mem=4454076b6d86 led=d6a26ba1e6f5
111 restart mem=4454076b6d86 led=d6a26ba1e6f5
112 schedule p/g0 nothing mem=4454076b6d86 led=d6a26ba1e6f5
113 spend p/g0>p/g0/l6 true mem=4454076b6d86 led=d6a26ba1e6f5
114 mint true mem=4454076b6d86 led=d6a26ba1e6f5
115 close p/g1>p/g1/l17 true mem=4454076b6d86 led=75b2b12b9120
116 spend p/g1>p/g1/l9 false mem=4454076b6d86 led=75b2b12b9120
117 toggle p/g0>p/g0/l4 mem=4454076b6d86 led=75b2b12b9120
118 toggle p/g1>p/g1/l15 mem=4454076b6d86 led=75b2b12b9120
119 schedule p delegated 1 mem=425952ab4d4f led=82fb68b95b51
    """,
    """
0 schedule p/g0 nothing mem=a31a0b48512e led=cfd9b6e81ee1
1 schedule p/g1 nothing mem=792417351bdb led=cfd9b6e81ee1
2 schedule p/g1 nothing mem=792417351bdb led=cfd9b6e81ee1
3 schedule p/g0 nothing mem=792417351bdb led=cfd9b6e81ee1
4 mint true mem=792417351bdb led=cfd9b6e81ee1
5 schedule p/g1 nothing mem=792417351bdb led=cfd9b6e81ee1
6 born p/g0>p/g0/l8 true mem=792417351bdb led=f78a760e8f08
7 born p/g0>p/g0/l9 true mem=792417351bdb led=997e7dd320e1
8 schedule p/g1 nothing mem=792417351bdb led=997e7dd320e1
9 mint true mem=792417351bdb led=997e7dd320e1
10 close p/g1>p/g1/l7 true mem=792417351bdb led=479b0ac10d5e
11 mint true mem=792417351bdb led=479b0ac10d5e
12 schedule p delegated 6 mem=a3c78d542fa9 led=6de656ea00e6
13 mint true mem=a3c78d542fa9 led=6de656ea00e6
14 schedule p delegated 1 mem=fd4a3d3d8e62 led=3cf4238ef476
15 mint true mem=fd4a3d3d8e62 led=3cf4238ef476
16 close p/g1>p/g1/l6 true mem=fd4a3d3d8e62 led=409ad9b60b57
17 mint true mem=fd4a3d3d8e62 led=409ad9b60b57
18 mint true mem=fd4a3d3d8e62 led=409ad9b60b57
19 restart mem=fd4a3d3d8e62 led=409ad9b60b57
20 toggle p/g0>p/g0/l9 mem=fd4a3d3d8e62 led=409ad9b60b57
21 born p/g1>p/g1/l10 true mem=fd4a3d3d8e62 led=353bfe9b66ee
22 schedule p delegated 4 mem=022d68ad4d9a led=edf2278adf08
23 mint true mem=022d68ad4d9a led=edf2278adf08
24 schedule p delegated 3 mem=46260675c8a8 led=3ad62f135238
25 schedule p/g0 delegated 11 mem=6cff2fd832d2 led=4d1323aa7df2
26 schedule p/g1 delegated 12 mem=c8fa3a130e64 led=a1b43350ae3c
27 close p/g0>p/g0/l9 true mem=c8fa3a130e64 led=359b49b8ccc4
28 mint true mem=c8fa3a130e64 led=359b49b8ccc4
29 born p/g0>p/g0/l11 true mem=c8fa3a130e64 led=8a4a0c7dad55
30 schedule p/g0 nothing mem=9d55a82f5cc1 led=8a4a0c7dad55
31 spend p/g0>p/g0/l5 false mem=9d55a82f5cc1 led=8a4a0c7dad55
32 mint true mem=9d55a82f5cc1 led=8a4a0c7dad55
33 toggle p/g0>p/g0/l11 mem=9d55a82f5cc1 led=8a4a0c7dad55
34 schedule p/g0 nothing mem=d8b4a1fce2ba led=8a4a0c7dad55
35 schedule p delegated 3 mem=ad341dad7e8a led=a5f6499c61aa
36 schedule p/g0 delegated 1 mem=bae3c018a3e8 led=108a1ebb7a7a
37 schedule p/g0 nothing mem=bae3c018a3e8 led=108a1ebb7a7a
38 schedule p/g1 delegated 3 mem=47962ef134b4 led=e23d6ac5d294
39 toggle p/g1>p/g1/l7 mem=47962ef134b4 led=e23d6ac5d294
40 schedule p/g0 nothing mem=47962ef134b4 led=e23d6ac5d294
41 release p/g1>p/g1/l0 true mem=47962ef134b4 led=e23d6ac5d294
42 close p/g0>p/g0/l3 true mem=47962ef134b4 led=4f95153b355f
43 schedule p/g0 nothing mem=2de3b250776c led=4f95153b355f
44 born p/g0>p/g0/l12 true mem=2de3b250776c led=9b2029246e8e
45 mint true mem=2de3b250776c led=9b2029246e8e
46 schedule p/g1 delegated 2 mem=b1a0164bea01 led=94829f6d7c3c
47 mint true mem=b1a0164bea01 led=94829f6d7c3c
48 schedule p/g1 nothing mem=b1a0164bea01 led=94829f6d7c3c
49 schedule p/g0 nothing mem=d065d8712138 led=94829f6d7c3c
50 release p/g0>p/g0/l11 true mem=d065d8712138 led=94829f6d7c3c
51 born p/g1>p/g1/l13 true mem=d065d8712138 led=fa517253b816
52 schedule p delegated 2 mem=05991ad5379f led=dcf152b262ad
53 schedule p/g0 delegated 2 mem=60dde0e73b22 led=c91be18c32ee
54 mint true mem=60dde0e73b22 led=c91be18c32ee
55 toggle p/g1>p/g1/l0 mem=60dde0e73b22 led=c91be18c32ee
56 schedule p/g0 nothing mem=60dde0e73b22 led=c91be18c32ee
57 toggle p>p/g1 mem=60dde0e73b22 led=c91be18c32ee
58 toggle p>p/g1 mem=60dde0e73b22 led=c91be18c32ee
59 schedule p delegated 3 mem=c882107e3544 led=6fdfb32c069d
60 schedule p nothing mem=c882107e3544 led=6fdfb32c069d
61 toggle p/g0>p/g0/l11 mem=c882107e3544 led=6fdfb32c069d
62 schedule p nothing mem=c882107e3544 led=6fdfb32c069d
63 restart mem=c882107e3544 led=6fdfb32c069d
64 mint true mem=c882107e3544 led=6fdfb32c069d
65 close p/g0>p/g0/l3 true mem=c882107e3544 led=6fdfb32c069d
66 schedule p/g0 delegated 3 mem=4462d19d7d5b led=6b509bb6e941
67 schedule p/g0 nothing mem=4462d19d7d5b led=6b509bb6e941
68 schedule p/g1 delegated 1 mem=f4e0f14a28a0 led=b6fe727e3bd3
69 spend p/g1>p/g1/l4 false mem=f4e0f14a28a0 led=b6fe727e3bd3
70 schedule p/g1 nothing mem=f4e0f14a28a0 led=b6fe727e3bd3
71 schedule p delegated 2 mem=a802aef6e697 led=f03177b563a5
72 mint true mem=a802aef6e697 led=f03177b563a5
73 spend p/g0>p/g0/l12 true mem=a802aef6e697 led=f03177b563a5
74 born p/g0>p/g0/l14 true mem=a802aef6e697 led=714f51819e21
75 spend p/g1>p/g1/l6 false mem=a802aef6e697 led=714f51819e21
76 close p/g0>p/g0/l11 true mem=a802aef6e697 led=9b825ec04f49
77 toggle p/g1>p/g1/l7 mem=a802aef6e697 led=9b825ec04f49
78 toggle p/g0>p/g0/l1 mem=a802aef6e697 led=9b825ec04f49
79 mint true mem=a802aef6e697 led=9b825ec04f49
80 toggle p/g0>p/g0/l1 mem=a802aef6e697 led=9b825ec04f49
81 mint true mem=a802aef6e697 led=9b825ec04f49
82 mint true mem=a802aef6e697 led=9b825ec04f49
83 schedule p delegated 7 mem=3bc4adf791ef led=c90ed7b902a7
84 close p/g0>p/g0/l5 true mem=3bc4adf791ef led=45d9f608166c
85 schedule p/g1 nothing mem=3bc4adf791ef led=45d9f608166c
86 close p/g1>p/g1/l0 true mem=3bc4adf791ef led=310f55d84a6f
87 schedule p/g1 nothing mem=c94805eb105a led=310f55d84a6f
88 schedule p/g0 delegated 8 mem=1f97a3e773a6 led=a5250951995d
89 born p/g1>p/g1/l15 true mem=1f97a3e773a6 led=e7aadcbe7066
90 born p/g0>p/g0/l16 true mem=1f97a3e773a6 led=4d495ce15830
91 schedule p/g1 nothing mem=553962a8f0f2 led=4d495ce15830
92 schedule p/g0 nothing mem=f6fa240ee9a3 led=4d495ce15830
93 schedule p nothing mem=f6fa240ee9a3 led=4d495ce15830
94 toggle p/g0>p/g0/l12 mem=f6fa240ee9a3 led=4d495ce15830
95 schedule p/g1 nothing mem=f6fa240ee9a3 led=4d495ce15830
96 close p/g1>p/g1/l2 true mem=f6fa240ee9a3 led=b839c28d0a48
97 schedule p nothing mem=f6fa240ee9a3 led=b839c28d0a48
98 schedule p/g1 nothing mem=1bc34a2c14b8 led=b839c28d0a48
99 schedule p/g0 nothing mem=1bc34a2c14b8 led=b839c28d0a48
100 toggle p/g0>p/g0/l11 mem=1bc34a2c14b8 led=b839c28d0a48
101 restart mem=1bc34a2c14b8 led=b839c28d0a48
102 spend p/g0>p/g0/l16 false mem=1bc34a2c14b8 led=b839c28d0a48
103 mint true mem=1bc34a2c14b8 led=b839c28d0a48
104 schedule p delegated 2 mem=4f83a425fe7b led=66a5db071cd4
105 close p/g1>p/g1/l4 true mem=4f83a425fe7b led=1fd1b51dbefe
106 toggle p/g0>p/g0/l5 mem=4f83a425fe7b led=1fd1b51dbefe
107 restart mem=4f83a425fe7b led=1fd1b51dbefe
108 close p/g1>p/g1/l6 true mem=4f83a425fe7b led=1fd1b51dbefe
109 restart mem=4f83a425fe7b led=1fd1b51dbefe
110 close p/g0>p/g0/l9 true mem=4f83a425fe7b led=1fd1b51dbefe
111 release p/g0>p/g0/l14 true mem=4f83a425fe7b led=1fd1b51dbefe
112 toggle p/g0>p/g0/l8 mem=4f83a425fe7b led=1fd1b51dbefe
113 restart mem=4f83a425fe7b led=1fd1b51dbefe
114 release p/g0>p/g0/l16 false mem=4f83a425fe7b led=1fd1b51dbefe
115 restart mem=4f83a425fe7b led=1fd1b51dbefe
116 toggle p/g0>p/g0/l16 mem=4f83a425fe7b led=1fd1b51dbefe
117 toggle p/g1>p/g1/l6 mem=4f83a425fe7b led=1fd1b51dbefe
118 born p/g1>p/g1/l17 true mem=4f83a425fe7b led=706255460360
119 schedule p/g0 delegated 5 mem=08e6d6d68a13 led=dedd914032b5
    """,
    """
0 schedule p/g1 nothing mem=48fa062be3cb led=8b40e2332e2c
1 toggle p>p/g1 mem=48fa062be3cb led=8b40e2332e2c
2 schedule p/g0 nothing mem=7112c8a5f590 led=8b40e2332e2c
3 schedule p nothing mem=3ad1036037d4 led=8b40e2332e2c
4 toggle p/g0>p/g0/l5 mem=3ad1036037d4 led=8b40e2332e2c
5 schedule p/g1 nothing mem=3ad1036037d4 led=8b40e2332e2c
6 mint true mem=3ad1036037d4 led=8b40e2332e2c
7 schedule p/g1 nothing mem=3ad1036037d4 led=8b40e2332e2c
8 schedule p/g0 nothing mem=2410a6687cc5 led=8b40e2332e2c
9 born p/g1>p/g1/l6 true mem=2410a6687cc5 led=dc223dc62864
10 mint true mem=2410a6687cc5 led=dc223dc62864
11 close p/g1>p/g1/l6 true mem=2410a6687cc5 led=dda720d4d486
12 close p/g1>p/g1/l6 true mem=2410a6687cc5 led=dda720d4d486
13 schedule p delegated 5 mem=2b9a1a564add led=7babdfa1560e
14 close p/g0>p/g0/l5 true mem=2b9a1a564add led=9c1bbfcc9ba7
15 toggle p>p/g0 mem=2b9a1a564add led=9c1bbfcc9ba7
16 schedule p nothing mem=ec334b60fe35 led=9c1bbfcc9ba7
17 toggle p/g1>p/g1/l3 mem=ec334b60fe35 led=9c1bbfcc9ba7
18 spend p/g0>p/g0/l5 false mem=ec334b60fe35 led=9c1bbfcc9ba7
19 toggle p/g0>p/g0/l4 mem=ec334b60fe35 led=9c1bbfcc9ba7
20 schedule p/g0 delegated 3 mem=ac3fb52c5b5b led=5431e6d784eb
21 toggle p/g1>p/g1/l3 mem=ac3fb52c5b5b led=5431e6d784eb
22 release p/g1>p/g1/l1 false mem=ac3fb52c5b5b led=5431e6d784eb
23 schedule p/g0 nothing mem=ac3fb52c5b5b led=5431e6d784eb
24 toggle p/g1>p/g1/l6 mem=ac3fb52c5b5b led=5431e6d784eb
25 mint true mem=ac3fb52c5b5b led=5431e6d784eb
26 close p/g0>p/g0/l2 true mem=ac3fb52c5b5b led=f183837cf7e7
27 release p/g0>p/g0/l5 false mem=ac3fb52c5b5b led=f183837cf7e7
28 schedule p/g0 nothing mem=43fd37bfb066 led=f183837cf7e7
29 schedule p nothing mem=43fd37bfb066 led=f183837cf7e7
30 schedule p/g1 nothing mem=43fd37bfb066 led=f183837cf7e7
31 mint true mem=43fd37bfb066 led=f183837cf7e7
32 toggle p/g1>p/g1/l3 mem=43fd37bfb066 led=f183837cf7e7
33 restart mem=43fd37bfb066 led=f183837cf7e7
34 toggle p/g1>p/g1/l3 mem=43fd37bfb066 led=f183837cf7e7
35 schedule p/g0 nothing mem=43fd37bfb066 led=f183837cf7e7
36 schedule p nothing mem=43fd37bfb066 led=f183837cf7e7
37 mint true mem=43fd37bfb066 led=f183837cf7e7
38 toggle p/g0>p/g0/l2 mem=43fd37bfb066 led=f183837cf7e7
39 release p/g0>p/g0/l4 false mem=43fd37bfb066 led=f183837cf7e7
40 release p/g1>p/g1/l6 false mem=43fd37bfb066 led=f183837cf7e7
41 toggle p/g0>p/g0/l2 mem=43fd37bfb066 led=f183837cf7e7
42 schedule p/g1 nothing mem=43fd37bfb066 led=f183837cf7e7
43 mint true mem=43fd37bfb066 led=f183837cf7e7
44 toggle p/g1>p/g1/l3 mem=43fd37bfb066 led=f183837cf7e7
45 mint true mem=43fd37bfb066 led=f183837cf7e7
46 schedule p/g1 nothing mem=941c915948dc led=f183837cf7e7
47 schedule p/g1 nothing mem=941c915948dc led=f183837cf7e7
48 close p/g1>p/g1/l1 true mem=941c915948dc led=4fc4f5543665
49 close p/g1>p/g1/l6 true mem=941c915948dc led=4fc4f5543665
50 schedule p/g0 nothing mem=941c915948dc led=4fc4f5543665
51 toggle p/g1>p/g1/l3 mem=941c915948dc led=4fc4f5543665
52 close p/g0>p/g0/l4 true mem=941c915948dc led=50f536c40116
53 schedule p nothing mem=941c915948dc led=50f536c40116
54 toggle p>p/g1 mem=941c915948dc led=50f536c40116
55 toggle p>p/g0 mem=941c915948dc led=50f536c40116
56 release p/g0>p/g0/l0 false mem=941c915948dc led=50f536c40116
57 release p/g1>p/g1/l6 false mem=941c915948dc led=50f536c40116
58 schedule p delegated 2 mem=4710220c14cf led=0975d2c0dde4
59 schedule p/g1 nothing mem=64a3dd2a88f5 led=0975d2c0dde4
60 schedule p/g0 nothing mem=d828040ecda6 led=0975d2c0dde4
61 toggle p/g1>p/g1/l3 mem=d828040ecda6 led=0975d2c0dde4
62 schedule p/g1 delegated 3 mem=03bac466dbff led=d7a82ca50a6d
63 mint true mem=03bac466dbff led=d7a82ca50a6d
64 spend p/g1>p/g1/l6 false mem=03bac466dbff led=d7a82ca50a6d
65 mint true mem=03bac466dbff led=d7a82ca50a6d
66 schedule p/g0 nothing mem=03bac466dbff led=d7a82ca50a6d
67 schedule p/g1 nothing mem=03bac466dbff led=d7a82ca50a6d
68 toggle p>p/g1 mem=03bac466dbff led=d7a82ca50a6d
69 close p/g0>p/g0/l4 true mem=03bac466dbff led=d7a82ca50a6d
70 mint true mem=03bac466dbff led=d7a82ca50a6d
71 schedule p/g1 nothing mem=03bac466dbff led=d7a82ca50a6d
72 schedule p nothing mem=03bac466dbff led=d7a82ca50a6d
73 born p/g0>p/g0/l7 true mem=03bac466dbff led=72d202370123
74 born p/g0>p/g0/l8 true mem=03bac466dbff led=bf8db6b59807
75 restart mem=03bac466dbff led=bf8db6b59807
76 restart mem=03bac466dbff led=bf8db6b59807
77 born p/g1>p/g1/l9 true mem=03bac466dbff led=7ebbde532a8d
78 close p/g1>p/g1/l6 true mem=03bac466dbff led=7ebbde532a8d
79 mint true mem=03bac466dbff led=7ebbde532a8d
80 restart mem=03bac466dbff led=7ebbde532a8d
81 schedule p/g1 nothing mem=9d3058adb96e led=7ebbde532a8d
82 schedule p/g1 nothing mem=9d3058adb96e led=7ebbde532a8d
83 born p/g1>p/g1/l10 true mem=9d3058adb96e led=53d625efa3ec
84 toggle p/g0>p/g0/l7 mem=9d3058adb96e led=53d625efa3ec
85 schedule p nothing mem=9d3058adb96e led=53d625efa3ec
86 schedule p nothing mem=9d3058adb96e led=53d625efa3ec
87 schedule p/g0 delegated 4 mem=57b0d0521882 led=bedaf8bb542f
88 schedule p/g1 nothing mem=63df2ba30717 led=bedaf8bb542f
89 restart mem=63df2ba30717 led=bedaf8bb542f
90 spend p/g0>p/g0/l8 true mem=63df2ba30717 led=bedaf8bb542f
91 toggle p/g1>p/g1/l10 mem=63df2ba30717 led=bedaf8bb542f
92 schedule p delegated 1 mem=99ab37aa2373 led=ffb64dde98fa
93 schedule p/g1 nothing mem=21b74c3fd64a led=ffb64dde98fa
94 schedule p/g1 nothing mem=21b74c3fd64a led=ffb64dde98fa
95 schedule p nothing mem=21b74c3fd64a led=ffb64dde98fa
96 schedule p/g1 nothing mem=21b74c3fd64a led=ffb64dde98fa
97 restart mem=21b74c3fd64a led=ffb64dde98fa
98 release p/g0>p/g0/l7 false mem=21b74c3fd64a led=ffb64dde98fa
99 schedule p/g1 nothing mem=21b74c3fd64a led=ffb64dde98fa
100 schedule p/g1 nothing mem=21b74c3fd64a led=ffb64dde98fa
101 toggle p/g0>p/g0/l7 mem=21b74c3fd64a led=ffb64dde98fa
102 schedule p/g0 delegated 1 mem=69abea37cdb1 led=a107f4261400
103 restart mem=69abea37cdb1 led=a107f4261400
104 schedule p/g1 nothing mem=69abea37cdb1 led=a107f4261400
105 schedule p/g1 nothing mem=69abea37cdb1 led=a107f4261400
106 release p/g0>p/g0/l4 false mem=69abea37cdb1 led=a107f4261400
107 schedule p/g1 nothing mem=69abea37cdb1 led=a107f4261400
108 mint true mem=69abea37cdb1 led=a107f4261400
109 schedule p/g1 nothing mem=69abea37cdb1 led=a107f4261400
110 toggle p/g1>p/g1/l10 mem=69abea37cdb1 led=a107f4261400
111 toggle p>p/g1 mem=69abea37cdb1 led=a107f4261400
112 close p/g1>p/g1/l1 true mem=69abea37cdb1 led=a107f4261400
113 schedule p/g0 nothing mem=69abea37cdb1 led=a107f4261400
114 close p/g1>p/g1/l10 true mem=69abea37cdb1 led=4b664e1bf63b
115 born p/g1>p/g1/l11 true mem=69abea37cdb1 led=b037c87131a7
116 mint true mem=69abea37cdb1 led=b037c87131a7
117 toggle p/g1>p/g1/l6 mem=69abea37cdb1 led=b037c87131a7
118 mint true mem=69abea37cdb1 led=b037c87131a7
119 restart mem=69abea37cdb1 led=b037c87131a7
    """,
    """
0 restart mem=8c132552e765 led=5c235fd3b6b5
1 spend p/g1>p/g1/l2 false mem=8c132552e765 led=5c235fd3b6b5
2 schedule p/g1 nothing mem=5a7803c487b1 led=5c235fd3b6b5
3 mint true mem=5a7803c487b1 led=5c235fd3b6b5
4 mint true mem=5a7803c487b1 led=5c235fd3b6b5
5 mint true mem=5a7803c487b1 led=5c235fd3b6b5
6 release p/g1>p/g1/l0 false mem=5a7803c487b1 led=5c235fd3b6b5
7 born p/g0>p/g0/l5 true mem=5a7803c487b1 led=6624d65540ee
8 restart mem=5a7803c487b1 led=6624d65540ee
9 spend p/g0>p/g0/l3 false mem=5a7803c487b1 led=6624d65540ee
10 toggle p/g0>p/g0/l5 mem=5a7803c487b1 led=6624d65540ee
11 mint true mem=5a7803c487b1 led=6624d65540ee
12 restart mem=5a7803c487b1 led=6624d65540ee
13 schedule p delegated 7 mem=8aa8ce508c2f led=2de755aecc83
14 mint true mem=8aa8ce508c2f led=2de755aecc83
15 toggle p/g0>p/g0/l3 mem=8aa8ce508c2f led=2de755aecc83
16 restart mem=8aa8ce508c2f led=2de755aecc83
17 mint true mem=8aa8ce508c2f led=2de755aecc83
18 restart mem=8aa8ce508c2f led=2de755aecc83
19 toggle p/g1>p/g1/l4 mem=8aa8ce508c2f led=2de755aecc83
20 spend p/g1>p/g1/l1 false mem=8aa8ce508c2f led=2de755aecc83
21 mint true mem=8aa8ce508c2f led=2de755aecc83
22 schedule p delegated 5 mem=c47cf8b05abb led=07ab16585be3
23 schedule p/g1 delegated 4 mem=75a21bb86909 led=f8ca118b7fae
24 born p/g0>p/g0/l6 true mem=75a21bb86909 led=5326de7538aa
25 toggle p/g1>p/g1/l0 mem=75a21bb86909 led=5326de7538aa
26 schedule p/g0 nothing mem=9aff511922ed led=5326de7538aa
27 born p/g1>p/g1/l7 true mem=9aff511922ed led=570946b1e856
28 schedule p nothing mem=9aff511922ed led=570946b1e856
29 toggle p/g0>p/g0/l5 mem=9aff511922ed led=570946b1e856
30 schedule p nothing mem=9aff511922ed led=570946b1e856
31 close p/g0>p/g0/l3 true mem=9aff511922ed led=e136906ede42
32 close p/g1>p/g1/l4 true mem=9aff511922ed led=76d21ecd8ca3
33 close p/g0>p/g0/l3 true mem=9aff511922ed led=76d21ecd8ca3
34 mint true mem=9aff511922ed led=76d21ecd8ca3
35 toggle p/g0>p/g0/l6 mem=9aff511922ed led=76d21ecd8ca3
36 schedule p/g0 delegated 10 mem=c5233f895336 led=2d14485647d4
37 schedule p/g1 nothing mem=35a30523250c led=2d14485647d4
38 restart mem=35a30523250c led=2d14485647d4
39 schedule p/g0 nothing mem=35a30523250c led=2d14485647d4
40 release p/g1>p/g1/l2 false mem=35a30523250c led=2d14485647d4
41 born p/g1>p/g1/l8 true mem=35a30523250c led=6115c6ad084d
42 schedule p/g0 nothing mem=35a30523250c led=6115c6ad084d
43 schedule p/g0 nothing mem=35a30523250c led=6115c6ad084d
44 mint true mem=35a30523250c led=6115c6ad084d
45 toggle p>p/g1 mem=35a30523250c led=6115c6ad084d
46 restart mem=35a30523250c led=6115c6ad084d
47 close p/g1>p/g1/l1 true mem=35a30523250c led=475122fb66a8
48 schedule p delegated 6 mem=4d70ae266c42 led=2d250b680e41
49 schedule p nothing mem=4d70ae266c42 led=2d250b680e41
50 toggle p>p/g0 mem=4d70ae266c42 led=2d250b680e41
51 mint true mem=4d70ae266c42 led=2d250b680e41
52 toggle p/g1>p/g1/l1 mem=4d70ae266c42 led=2d250b680e41
53 schedule p/g0 delegated 2 mem=18371842cbe9 led=6b22974e6e25
54 toggle p/g1>p/g1/l0 mem=18371842cbe9 led=6b22974e6e25
55 spend p/g1>p/g1/l8 false mem=18371842cbe9 led=6b22974e6e25
56 schedule p/g1 delegated 4 mem=848354467756 led=81f6e10d8096
57 release p/g0>p/g0/l3 false mem=848354467756 led=81f6e10d8096
58 close p/g1>p/g1/l2 true mem=848354467756 led=65f4c849c386
59 release p/g1>p/g1/l2 false mem=848354467756 led=65f4c849c386
60 release p/g1>p/g1/l8 true mem=848354467756 led=65f4c849c386
61 schedule p/g0 nothing mem=848354467756 led=65f4c849c386
62 spend p/g0>p/g0/l6 true mem=848354467756 led=65f4c849c386
63 schedule p/g0 delegated 1 mem=90a5d358880e led=47175620d40a
64 schedule p nothing mem=fb797ce5aeea led=47175620d40a
65 mint true mem=fb797ce5aeea led=47175620d40a
66 spend p/g1>p/g1/l0 true mem=fb797ce5aeea led=47175620d40a
67 toggle p/g0>p/g0/l6 mem=fb797ce5aeea led=47175620d40a
68 schedule p nothing mem=fb797ce5aeea led=47175620d40a
69 schedule p/g1 delegated 2 mem=9e4dff543ec6 led=63744dff932d
70 spend p/g1>p/g1/l1 false mem=9e4dff543ec6 led=63744dff932d
71 release p/g0>p/g0/l6 true mem=9e4dff543ec6 led=63744dff932d
72 restart mem=9e4dff543ec6 led=63744dff932d
73 release p/g1>p/g1/l2 false mem=9e4dff543ec6 led=63744dff932d
74 born p/g0>p/g0/l9 true mem=9e4dff543ec6 led=2f7729cac8e4
75 schedule p/g1 nothing mem=9e4dff543ec6 led=2f7729cac8e4
76 schedule p nothing mem=9e4dff543ec6 led=2f7729cac8e4
77 schedule p/g1 nothing mem=9e4dff543ec6 led=2f7729cac8e4
78 mint true mem=9e4dff543ec6 led=2f7729cac8e4
79 toggle p/g1>p/g1/l2 mem=9e4dff543ec6 led=2f7729cac8e4
80 born p/g0>p/g0/l10 true mem=9e4dff543ec6 led=9384ad158af6
81 toggle p/g0>p/g0/l3 mem=9e4dff543ec6 led=9384ad158af6
82 mint true mem=9e4dff543ec6 led=9384ad158af6
83 schedule p/g0 delegated 4 mem=6cd0d376c548 led=4ac488f9634f
84 release p/g1>p/g1/l8 true mem=6cd0d376c548 led=4ac488f9634f
85 mint true mem=6cd0d376c548 led=4ac488f9634f
86 schedule p/g1 delegated 2 mem=ce5a5b00b022 led=aaee814c8f0d
87 close p/g1>p/g1/l8 true mem=ce5a5b00b022 led=0cf6bfa8b9e0
88 spend p/g0>p/g0/l9 false mem=ce5a5b00b022 led=0cf6bfa8b9e0
89 close p/g0>p/g0/l5 true mem=ce5a5b00b022 led=50c9d37dc8e4
90 schedule p nothing mem=ce5a5b00b022 led=50c9d37dc8e4
91 schedule p nothing mem=ce5a5b00b022 led=50c9d37dc8e4
92 schedule p/g0 nothing mem=902990e0a023 led=50c9d37dc8e4
93 close p/g1>p/g1/l1 true mem=902990e0a023 led=50c9d37dc8e4
94 schedule p nothing mem=902990e0a023 led=50c9d37dc8e4
95 close p/g1>p/g1/l1 true mem=902990e0a023 led=50c9d37dc8e4
96 toggle p/g1>p/g1/l4 mem=902990e0a023 led=50c9d37dc8e4
97 mint true mem=902990e0a023 led=50c9d37dc8e4
98 mint true mem=902990e0a023 led=50c9d37dc8e4
99 mint true mem=902990e0a023 led=50c9d37dc8e4
100 release p/g1>p/g1/l4 false mem=902990e0a023 led=50c9d37dc8e4
101 schedule p/g0 nothing mem=902990e0a023 led=50c9d37dc8e4
102 born p/g1>p/g1/l11 true mem=902990e0a023 led=e2f52182cad4
103 schedule p/g0 nothing mem=902990e0a023 led=e2f52182cad4
104 release p/g1>p/g1/l7 false mem=902990e0a023 led=e2f52182cad4
105 schedule p/g1 nothing mem=c3021931d668 led=e2f52182cad4
106 spend p/g0>p/g0/l10 true mem=c3021931d668 led=e2f52182cad4
107 close p/g1>p/g1/l11 true mem=c3021931d668 led=aab690ccb7c0
108 schedule p nothing mem=c3021931d668 led=aab690ccb7c0
109 toggle p>p/g1 mem=c3021931d668 led=aab690ccb7c0
110 release p/g0>p/g0/l3 false mem=c3021931d668 led=aab690ccb7c0
111 release p/g0>p/g0/l3 false mem=c3021931d668 led=aab690ccb7c0
112 close p/g1>p/g1/l2 true mem=c3021931d668 led=aab690ccb7c0
113 toggle p/g1>p/g1/l0 mem=c3021931d668 led=aab690ccb7c0
114 toggle p/g1>p/g1/l4 mem=c3021931d668 led=aab690ccb7c0
115 schedule p/g0 delegated 2 mem=f10a178f285e led=3bd8cb7959c0
116 schedule p delegated 2 mem=57314ee35196 led=efaac5b20156
117 release p/g0>p/g0/l6 true mem=57314ee35196 led=efaac5b20156
118 schedule p nothing mem=57314ee35196 led=efaac5b20156
119 toggle p/g1>p/g1/l11 mem=57314ee35196 led=efaac5b20156
    """,
    """
0 mint true mem=8c132552e765 led=6b6e54ab07d4
1 born p/g1>p/g1/l7 true mem=8c132552e765 led=59dce55f6ad6
2 schedule p delegated 2 mem=1db0f791d436 led=61998d8cd03f
3 born p/g1>p/g1/l8 true mem=1db0f791d436 led=167d673e30cd
4 mint true mem=1db0f791d436 led=167d673e30cd
5 close p/g1>p/g1/l8 true mem=1db0f791d436 led=eed7dc2643b4
6 schedule p/g1 delegated 1 mem=a06cd22b1b01 led=34d7a8db46fb
7 schedule p delegated 1 mem=9f7d1626cd0e led=a03585123c11
8 release p/g1>p/g1/l8 false mem=9f7d1626cd0e led=a03585123c11
9 close p/g0>p/g0/l3 true mem=9f7d1626cd0e led=37da23ae0824
10 restart mem=9f7d1626cd0e led=37da23ae0824
11 schedule p/g0 delegated 2 mem=866b18809648 led=f0fdd67cf704
12 born p/g0>p/g0/l9 true mem=866b18809648 led=d633133f46d6
13 schedule p/g1 nothing mem=866b18809648 led=d633133f46d6
14 schedule p nothing mem=866b18809648 led=d633133f46d6
15 schedule p nothing mem=866b18809648 led=d633133f46d6
16 born p/g1>p/g1/l10 true mem=866b18809648 led=232b7b0cc1f1
17 close p/g1>p/g1/l5 true mem=866b18809648 led=7f0148e35b69
18 mint true mem=866b18809648 led=7f0148e35b69
19 toggle p/g1>p/g1/l4 mem=866b18809648 led=7f0148e35b69
20 toggle p/g1>p/g1/l5 mem=866b18809648 led=7f0148e35b69
21 mint true mem=866b18809648 led=7f0148e35b69
22 mint true mem=866b18809648 led=7f0148e35b69
23 born p/g0>p/g0/l11 true mem=866b18809648 led=3cf2189c53db
24 schedule p/g1 nothing mem=32166c6f0acb led=3cf2189c53db
25 toggle p/g0>p/g0/l6 mem=32166c6f0acb led=3cf2189c53db
26 schedule p/g1 nothing mem=32166c6f0acb led=3cf2189c53db
27 toggle p/g0>p/g0/l11 mem=32166c6f0acb led=3cf2189c53db
28 mint true mem=32166c6f0acb led=3cf2189c53db
29 release p/g1>p/g1/l7 false mem=32166c6f0acb led=3cf2189c53db
30 schedule p delegated 8 mem=ea92ab3c33f1 led=a8add6048f01
31 toggle p/g0>p/g0/l11 mem=ea92ab3c33f1 led=a8add6048f01
32 restart mem=ea92ab3c33f1 led=a8add6048f01
33 restart mem=ea92ab3c33f1 led=a8add6048f01
34 schedule p/g0 delegated 4 mem=9bec956d9f53 led=d636091a9f1d
35 mint true mem=9bec956d9f53 led=d636091a9f1d
36 schedule p/g0 nothing mem=9bec956d9f53 led=d636091a9f1d
37 close p/g1>p/g1/l4 true mem=9bec956d9f53 led=4568c9d45a4c
38 spend p/g0>p/g0/l0 false mem=9bec956d9f53 led=4568c9d45a4c
39 schedule p/g1 delegated 4 mem=8b069c3f8184 led=34c877651ab7
40 schedule p delegated 6 mem=e8c8239eb559 led=359e6ed2c8e7
41 mint true mem=e8c8239eb559 led=359e6ed2c8e7
42 close p/g1>p/g1/l7 true mem=e8c8239eb559 led=7fe30137b86b
43 toggle p>p/g1 mem=e8c8239eb559 led=7fe30137b86b
44 release p/g1>p/g1/l7 false mem=e8c8239eb559 led=7fe30137b86b
45 toggle p/g0>p/g0/l3 mem=e8c8239eb559 led=7fe30137b86b
46 close p/g0>p/g0/l3 true mem=e8c8239eb559 led=7fe30137b86b
47 spend p/g1>p/g1/l8 false mem=e8c8239eb559 led=7fe30137b86b
48 release p/g0>p/g0/l11 true mem=e8c8239eb559 led=7fe30137b86b
49 restart mem=e8c8239eb559 led=7fe30137b86b
50 toggle p>p/g0 mem=e8c8239eb559 led=7fe30137b86b
51 spend p/g1>p/g1/l8 false mem=e8c8239eb559 led=7fe30137b86b
52 schedule p/g1 nothing mem=a9dc8d662d8b led=7fe30137b86b
53 schedule p/g1 nothing mem=a9dc8d662d8b led=7fe30137b86b
54 schedule p/g0 delegated 4 mem=98b5506811b9 led=0e0fd237d7ef
55 schedule p/g1 nothing mem=98b5506811b9 led=0e0fd237d7ef
56 mint true mem=98b5506811b9 led=0e0fd237d7ef
57 spend p/g1>p/g1/l4 true mem=98b5506811b9 led=0e0fd237d7ef
58 schedule p/g1 nothing mem=98b5506811b9 led=0e0fd237d7ef
59 spend p/g0>p/g0/l9 true mem=98b5506811b9 led=0e0fd237d7ef
60 born p/g1>p/g1/l12 true mem=98b5506811b9 led=a359e1cbf05f
61 schedule p/g0 nothing mem=98b5506811b9 led=a359e1cbf05f
62 mint true mem=98b5506811b9 led=a359e1cbf05f
63 schedule p nothing mem=47ec151838cd led=a359e1cbf05f
64 restart mem=47ec151838cd led=a359e1cbf05f
65 toggle p/g1>p/g1/l7 mem=47ec151838cd led=a359e1cbf05f
66 spend p/g1>p/g1/l5 false mem=47ec151838cd led=a359e1cbf05f
67 schedule p/g1 delegated 3 mem=ae75397a5f5a led=16cfce567db6
68 restart mem=ae75397a5f5a led=16cfce567db6
69 schedule p/g1 nothing mem=ae75397a5f5a led=16cfce567db6
70 spend p/g1>p/g1/l12 true mem=ae75397a5f5a led=16cfce567db6
71 schedule p nothing mem=ae75397a5f5a led=16cfce567db6
72 schedule p nothing mem=ae75397a5f5a led=16cfce567db6
73 close p/g0>p/g0/l9 true mem=ae75397a5f5a led=9d6ad322f1f1
74 toggle p/g1>p/g1/l4 mem=ae75397a5f5a led=9d6ad322f1f1
75 mint true mem=ae75397a5f5a led=9d6ad322f1f1
76 schedule p/g1 nothing mem=ae75397a5f5a led=9d6ad322f1f1
77 restart mem=ae75397a5f5a led=9d6ad322f1f1
78 spend p/g0>p/g0/l0 false mem=ae75397a5f5a led=9d6ad322f1f1
79 release p/g1>p/g1/l7 false mem=ae75397a5f5a led=9d6ad322f1f1
80 born p/g1>p/g1/l13 true mem=ae75397a5f5a led=131c89382222
81 restart mem=ae75397a5f5a led=131c89382222
82 close p/g1>p/g1/l7 true mem=ae75397a5f5a led=131c89382222
83 schedule p/g1 nothing mem=9f13e79c9cea led=131c89382222
84 mint true mem=9f13e79c9cea led=131c89382222
85 close p/g0>p/g0/l0 true mem=9f13e79c9cea led=8cac0ccb21dd
86 toggle p/g0>p/g0/l11 mem=9f13e79c9cea led=8cac0ccb21dd
87 schedule p nothing mem=9f13e79c9cea led=8cac0ccb21dd
88 restart mem=9f13e79c9cea led=8cac0ccb21dd
89 spend p/g1>p/g1/l12 true mem=9f13e79c9cea led=8cac0ccb21dd
90 toggle p/g0>p/g0/l1 mem=9f13e79c9cea led=8cac0ccb21dd
91 schedule p/g0 nothing mem=c6db54f6f5a1 led=8cac0ccb21dd
92 toggle p>p/g0 mem=c6db54f6f5a1 led=8cac0ccb21dd
93 toggle p/g1>p/g1/l5 mem=c6db54f6f5a1 led=8cac0ccb21dd
94 close p/g1>p/g1/l7 true mem=c6db54f6f5a1 led=8cac0ccb21dd
95 schedule p nothing mem=c6db54f6f5a1 led=8cac0ccb21dd
96 mint true mem=c6db54f6f5a1 led=8cac0ccb21dd
97 schedule p nothing mem=c6db54f6f5a1 led=8cac0ccb21dd
98 mint true mem=c6db54f6f5a1 led=8cac0ccb21dd
99 schedule p/g0 nothing mem=c6db54f6f5a1 led=8cac0ccb21dd
100 schedule p/g1 nothing mem=c6db54f6f5a1 led=8cac0ccb21dd
101 mint true mem=c6db54f6f5a1 led=8cac0ccb21dd
102 restart mem=c6db54f6f5a1 led=8cac0ccb21dd
103 close p/g0>p/g0/l11 true mem=c6db54f6f5a1 led=92523630cc44
104 schedule p/g1 nothing mem=c6db54f6f5a1 led=92523630cc44
105 schedule p nothing mem=c6db54f6f5a1 led=92523630cc44
106 close p/g1>p/g1/l7 true mem=c6db54f6f5a1 led=92523630cc44
107 schedule p nothing mem=c6db54f6f5a1 led=92523630cc44
108 close p/g0>p/g0/l9 true mem=c6db54f6f5a1 led=92523630cc44
109 mint true mem=c6db54f6f5a1 led=92523630cc44
110 toggle p/g1>p/g1/l4 mem=c6db54f6f5a1 led=92523630cc44
111 release p/g0>p/g0/l1 true mem=c6db54f6f5a1 led=92523630cc44
112 schedule p/g1 nothing mem=c6db54f6f5a1 led=92523630cc44
113 release p/g0>p/g0/l3 false mem=c6db54f6f5a1 led=92523630cc44
114 schedule p/g0 delegated 2 mem=f7e6951f5345 led=8d8eeb512a06
115 mint true mem=f7e6951f5345 led=8d8eeb512a06
116 toggle p/g0>p/g0/l1 mem=f7e6951f5345 led=8d8eeb512a06
117 restart mem=f7e6951f5345 led=8d8eeb512a06
118 toggle p/g0>p/g0/l3 mem=f7e6951f5345 led=8d8eeb512a06
119 schedule p/g1 nothing mem=f7e6951f5345 led=8d8eeb512a06
    """,
    """
0 schedule p/g1 nothing mem=abbf451e250c led=e806fc90f147
1 release p/g0>p/g0/l4 false mem=abbf451e250c led=e806fc90f147
2 schedule p nothing mem=0cefa5b45d02 led=e806fc90f147
3 schedule p/g0 nothing mem=8cce90265c6a led=e806fc90f147
4 toggle p/g0>p/g0/l0 mem=8cce90265c6a led=e806fc90f147
5 schedule p nothing mem=8cce90265c6a led=e806fc90f147
6 mint true mem=8cce90265c6a led=e806fc90f147
7 schedule p delegated 1 mem=371f932cb346 led=2f7e7510bdf3
8 release p/g1>p/g1/l2 false mem=371f932cb346 led=2f7e7510bdf3
9 mint true mem=371f932cb346 led=2f7e7510bdf3
10 schedule p/g0 delegated 1 mem=672277d0cd05 led=8bc853368d8a
11 toggle p/g0>p/g0/l0 mem=672277d0cd05 led=8bc853368d8a
12 mint true mem=672277d0cd05 led=8bc853368d8a
13 release p/g0>p/g0/l0 true mem=672277d0cd05 led=8bc853368d8a
14 schedule p/g1 nothing mem=672277d0cd05 led=8bc853368d8a
15 born p/g1>p/g1/l8 true mem=672277d0cd05 led=2d752ce4fcc6
16 spend p/g1>p/g1/l8 false mem=672277d0cd05 led=2d752ce4fcc6
17 mint true mem=672277d0cd05 led=2d752ce4fcc6
18 schedule p/g1 nothing mem=f2273a322cf9 led=2d752ce4fcc6
19 schedule p delegated 9 mem=37984f1c1b99 led=1c4c0d65213a
20 mint true mem=37984f1c1b99 led=1c4c0d65213a
21 mint true mem=37984f1c1b99 led=1c4c0d65213a
22 schedule p delegated 2 mem=34972eae7ec5 led=d18da782cc5e
23 mint true mem=34972eae7ec5 led=d18da782cc5e
24 mint true mem=34972eae7ec5 led=d18da782cc5e
25 toggle p/g0>p/g0/l4 mem=34972eae7ec5 led=d18da782cc5e
26 schedule p delegated 3 mem=cf1ef095ee2e led=86d882eed0c9
27 mint true mem=cf1ef095ee2e led=86d882eed0c9
28 mint true mem=cf1ef095ee2e led=86d882eed0c9
29 toggle p/g1>p/g1/l8 mem=cf1ef095ee2e led=86d882eed0c9
30 schedule p/g1 delegated 3 mem=67909fe09168 led=95060a6b9157
31 schedule p delegated 3 mem=7019b4f2a918 led=dcf86c84f329
32 schedule p nothing mem=7019b4f2a918 led=dcf86c84f329
33 schedule p nothing mem=7019b4f2a918 led=dcf86c84f329
34 schedule p/g1 delegated 1 mem=8edeab5edd68 led=0c9c0982eed8
35 born p/g1>p/g1/l9 true mem=8edeab5edd68 led=875ec8d63579
36 restart mem=8edeab5edd68 led=875ec8d63579
37 schedule p nothing mem=8edeab5edd68 led=875ec8d63579
38 schedule p/g1 nothing mem=5cc74018b6f2 led=875ec8d63579
39 spend p/g0>p/g0/l0 false mem=5cc74018b6f2 led=875ec8d63579
40 mint true mem=5cc74018b6f2 led=875ec8d63579
41 toggle p/g1>p/g1/l5 mem=5cc74018b6f2 led=875ec8d63579
42 schedule p/g1 nothing mem=c37c0a670c24 led=875ec8d63579
43 schedule p delegated 1 mem=b80186759d30 led=ab6342412bb5
44 born p/g0>p/g0/l10 true mem=b80186759d30 led=0b856f10d2b5
45 toggle p/g1>p/g1/l6 mem=b80186759d30 led=0b856f10d2b5
46 schedule p/g1 nothing mem=977570ec7d94 led=0b856f10d2b5
47 schedule p nothing mem=977570ec7d94 led=0b856f10d2b5
48 born p/g1>p/g1/l11 true mem=977570ec7d94 led=271b899aeea5
49 toggle p/g1>p/g1/l6 mem=977570ec7d94 led=271b899aeea5
50 schedule p/g0 delegated 5 mem=3ccf975d563c led=cf3e560bf447
51 close p/g1>p/g1/l3 true mem=3ccf975d563c led=b62dd00da885
52 schedule p/g1 nothing mem=ff3526b15a1b led=b62dd00da885
53 schedule p/g1 nothing mem=ff3526b15a1b led=b62dd00da885
54 schedule p nothing mem=ff3526b15a1b led=b62dd00da885
55 schedule p nothing mem=ff3526b15a1b led=b62dd00da885
56 toggle p/g1>p/g1/l9 mem=ff3526b15a1b led=b62dd00da885
57 mint true mem=ff3526b15a1b led=b62dd00da885
58 schedule p/g1 nothing mem=b2219cf171dd led=b62dd00da885
59 toggle p/g0>p/g0/l4 mem=b2219cf171dd led=b62dd00da885
60 schedule p/g1 nothing mem=b2219cf171dd led=b62dd00da885
61 schedule p/g0 nothing mem=b2219cf171dd led=b62dd00da885
62 restart mem=b2219cf171dd led=b62dd00da885
63 restart mem=b2219cf171dd led=b62dd00da885
64 schedule p delegated 3 mem=5e5d8ef12144 led=0aa43fae8ff2
65 schedule p/g1 delegated 1 mem=0d8b9c397cb4 led=81e301da9c1f
66 mint true mem=0d8b9c397cb4 led=81e301da9c1f
67 toggle p/g0>p/g0/l10 mem=0d8b9c397cb4 led=81e301da9c1f
68 schedule p/g1 nothing mem=0d8b9c397cb4 led=81e301da9c1f
69 spend p/g1>p/g1/l8 true mem=0d8b9c397cb4 led=81e301da9c1f
70 restart mem=0d8b9c397cb4 led=81e301da9c1f
71 restart mem=0d8b9c397cb4 led=81e301da9c1f
72 mint true mem=0d8b9c397cb4 led=81e301da9c1f
73 schedule p delegated 4 mem=f123957437a8 led=ba3ab92a7da0
74 born p/g1>p/g1/l12 true mem=f123957437a8 led=96e4018b61c3
75 mint true mem=f123957437a8 led=96e4018b61c3
76 release p/g1>p/g1/l9 false mem=f123957437a8 led=96e4018b61c3
77 mint true mem=f123957437a8 led=96e4018b61c3
78 schedule p/g0 delegated 5 mem=87fec9014a1e led=7aa567b35377
79 schedule p/g0 nothing mem=87fec9014a1e led=7aa567b35377
80 schedule p/g1 delegated 1 mem=f6c1569615ff led=102d975e33a6
81 mint true mem=f6c1569615ff led=102d975e33a6
82 born p/g1>p/g1/l13 true mem=f6c1569615ff led=e2a951bb0a25
83 mint true mem=f6c1569615ff led=e2a951bb0a25
84 toggle p/g1>p/g1/l6 mem=f6c1569615ff led=e2a951bb0a25
85 mint true mem=f6c1569615ff led=e2a951bb0a25
86 restart mem=f6c1569615ff led=e2a951bb0a25
87 mint true mem=f6c1569615ff led=e2a951bb0a25
88 schedule p/g0 nothing mem=f6c1569615ff led=e2a951bb0a25
89 born p/g1>p/g1/l14 true mem=f6c1569615ff led=b381df7b6bfb
90 schedule p/g0 nothing mem=f6c1569615ff led=b381df7b6bfb
91 close p/g1>p/g1/l8 true mem=f6c1569615ff led=2c17547ea1d1
92 release p/g1>p/g1/l9 false mem=f6c1569615ff led=2c17547ea1d1
93 schedule p delegated 9 mem=4edd9feb439a led=f2e1e738b6d0
94 schedule p nothing mem=4edd9feb439a led=f2e1e738b6d0
95 release p/g0>p/g0/l0 false mem=4edd9feb439a led=f2e1e738b6d0
96 restart mem=4edd9feb439a led=f2e1e738b6d0
97 spend p/g1>p/g1/l5 true mem=4edd9feb439a led=f2e1e738b6d0
98 schedule p/g0 nothing mem=4edd9feb439a led=f2e1e738b6d0
99 schedule p/g1 delegated 3 mem=f5a5bcf042c7 led=7d9aec648be1
100 spend p/g1>p/g1/l7 true mem=f5a5bcf042c7 led=7d9aec648be1
101 toggle p/g1>p/g1/l13 mem=f5a5bcf042c7 led=7d9aec648be1
102 schedule p/g0 nothing mem=f5a5bcf042c7 led=7d9aec648be1
103 born p/g0>p/g0/l15 true mem=f5a5bcf042c7 led=d09881d661b3
104 schedule p/g1 delegated 1 mem=2414690c0815 led=0e4b84cd629d
105 schedule p/g1 nothing mem=2414690c0815 led=0e4b84cd629d
106 release p/g1>p/g1/l2 false mem=2414690c0815 led=0e4b84cd629d
107 mint true mem=2414690c0815 led=0e4b84cd629d
108 schedule p/g1 nothing mem=2414690c0815 led=0e4b84cd629d
109 toggle p/g1>p/g1/l5 mem=2414690c0815 led=0e4b84cd629d
110 schedule p delegated 2 mem=b8a45fbbdcd3 led=d6cb9fc171c6
111 mint true mem=b8a45fbbdcd3 led=d6cb9fc171c6
112 schedule p/g0 nothing mem=7e207545f17c led=d6cb9fc171c6
113 schedule p delegated 3 mem=8b673b45a80e led=6a6ea3b4c70f
114 toggle p/g1>p/g1/l8 mem=8b673b45a80e led=6a6ea3b4c70f
115 release p/g1>p/g1/l6 true mem=8b673b45a80e led=6a6ea3b4c70f
116 spend p/g1>p/g1/l2 false mem=8b673b45a80e led=6a6ea3b4c70f
117 schedule p/g0 nothing mem=8b673b45a80e led=6a6ea3b4c70f
118 born p/g1>p/g1/l16 true mem=8b673b45a80e led=c13e27161dc8
119 close p/g1>p/g1/l2 true mem=8b673b45a80e led=a7b3ecde14e5
    """,
    """
0 restart mem=8c132552e765 led=81e86d432265
1 schedule p/g1 nothing mem=5f4db597e760 led=81e86d432265
2 toggle p/g0>p/g0/l6 mem=5f4db597e760 led=81e86d432265
3 toggle p/g0>p/g0/l6 mem=5f4db597e760 led=81e86d432265
4 schedule p/g0 nothing mem=e8dd5980db27 led=81e86d432265
5 schedule p/g0 nothing mem=e8dd5980db27 led=81e86d432265
6 schedule p/g1 nothing mem=e8dd5980db27 led=81e86d432265
7 schedule p/g1 nothing mem=e8dd5980db27 led=81e86d432265
8 toggle p/g1>p/g1/l1 mem=e8dd5980db27 led=81e86d432265
9 toggle p/g1>p/g1/l1 mem=e8dd5980db27 led=81e86d432265
10 schedule p/g0 nothing mem=e8dd5980db27 led=81e86d432265
11 born p/g1>p/g1/l8 true mem=e8dd5980db27 led=1ef8ae8eec4d
12 mint true mem=e8dd5980db27 led=1ef8ae8eec4d
13 schedule p/g0 nothing mem=e8dd5980db27 led=1ef8ae8eec4d
14 mint true mem=e8dd5980db27 led=1ef8ae8eec4d
15 schedule p/g1 nothing mem=3bdd2e0f3a9d led=1ef8ae8eec4d
16 schedule p/g0 nothing mem=3bdd2e0f3a9d led=1ef8ae8eec4d
17 close p/g0>p/g0/l2 true mem=3bdd2e0f3a9d led=b24bde9c3e01
18 restart mem=3bdd2e0f3a9d led=b24bde9c3e01
19 mint true mem=3bdd2e0f3a9d led=b24bde9c3e01
20 schedule p/g1 nothing mem=3bdd2e0f3a9d led=b24bde9c3e01
21 schedule p/g0 nothing mem=641f3b6f1dd2 led=b24bde9c3e01
22 born p/g0>p/g0/l9 true mem=641f3b6f1dd2 led=3a7eca364a7f
23 restart mem=641f3b6f1dd2 led=3a7eca364a7f
24 schedule p/g1 nothing mem=641f3b6f1dd2 led=3a7eca364a7f
25 schedule p delegated 8 mem=3e39e4c42d97 led=762debcd0bf4
26 mint true mem=3e39e4c42d97 led=762debcd0bf4
27 close p/g1>p/g1/l7 true mem=3e39e4c42d97 led=db8c53ce748f
28 schedule p/g1 delegated 9 mem=e78fbab93d1b led=f54116366bea
29 schedule p/g0 nothing mem=20b8ec1cf298 led=f54116366bea
30 schedule p delegated 3 mem=ee3bee5d59d7 led=2cfbf343f07c
31 mint true mem=ee3bee5d59d7 led=2cfbf343f07c
32 restart mem=ee3bee5d59d7 led=2cfbf343f07c
33 schedule p/g0 nothing mem=ee3bee5d59d7 led=2cfbf343f07c
34 schedule p/g1 nothing mem=ee3bee5d59d7 led=2cfbf343f07c
35 mint true mem=ee3bee5d59d7 led=2cfbf343f07c
36 toggle p/g1>p/g1/l4 mem=ee3bee5d59d7 led=2cfbf343f07c
37 mint true mem=ee3bee5d59d7 led=2cfbf343f07c
38 toggle p>p/g1 mem=ee3bee5d59d7 led=2cfbf343f07c
39 schedule p/g0 nothing mem=ee3bee5d59d7 led=2cfbf343f07c
40 toggle p>p/g0 mem=ee3bee5d59d7 led=2cfbf343f07c
41 schedule p nothing mem=9e01482a5127 led=2cfbf343f07c
42 mint true mem=9e01482a5127 led=2cfbf343f07c
43 close p/g0>p/g0/l2 true mem=9e01482a5127 led=2cfbf343f07c
44 mint true mem=9e01482a5127 led=2cfbf343f07c
45 mint true mem=9e01482a5127 led=2cfbf343f07c
46 schedule p/g1 delegated 2 mem=fa408dd06e63 led=f713229169e4
47 born p/g1>p/g1/l10 true mem=fa408dd06e63 led=58c41d73a621
48 release p/g0>p/g0/l0 false mem=fa408dd06e63 led=58c41d73a621
49 close p/g1>p/g1/l7 true mem=fa408dd06e63 led=58c41d73a621
50 schedule p nothing mem=fa408dd06e63 led=58c41d73a621
51 schedule p/g1 nothing mem=0355a646beed led=58c41d73a621
52 release p/g0>p/g0/l2 false mem=0355a646beed led=58c41d73a621
53 schedule p nothing mem=0355a646beed led=58c41d73a621
54 spend p/g0>p/g0/l2 false mem=0355a646beed led=58c41d73a621
55 spend p/g1>p/g1/l7 false mem=0355a646beed led=58c41d73a621
56 mint true mem=0355a646beed led=58c41d73a621
57 spend p/g0>p/g0/l6 false mem=0355a646beed led=58c41d73a621
58 schedule p/g1 nothing mem=0355a646beed led=58c41d73a621
59 toggle p/g1>p/g1/l4 mem=0355a646beed led=58c41d73a621
60 restart mem=0355a646beed led=58c41d73a621
61 born p/g0>p/g0/l11 true mem=0355a646beed led=2f951db3535b
62 schedule p/g1 nothing mem=0355a646beed led=2f951db3535b
63 mint true mem=0355a646beed led=2f951db3535b
64 close p/g1>p/g1/l8 true mem=0355a646beed led=ef6a92691248
65 close p/g0>p/g0/l9 true mem=0355a646beed led=ef5f3f34760b
66 mint true mem=0355a646beed led=ef5f3f34760b
67 born p/g1>p/g1/l12 true mem=0355a646beed led=60960d313f44
68 schedule p/g1 nothing mem=241ac890768f led=60960d313f44
69 release p/g1>p/g1/l4 true mem=241ac890768f led=60960d313f44
70 schedule p/g0 nothing mem=a52200620450 led=60960d313f44
71 mint true mem=a52200620450 led=60960d313f44
72 mint true mem=a52200620450 led=60960d313f44
73 toggle p/g1>p/g1/l4 mem=a52200620450 led=60960d313f44
74 mint true mem=a52200620450 led=60960d313f44
75 born p/g0>p/g0/l13 true mem=a52200620450 led=b898c497a68d
76 schedule p nothing mem=a52200620450 led=b898c497a68d
77 restart mem=a52200620450 led=b898c497a68d
78 spend p/g1>p/g1/l5 true mem=a52200620450 led=b898c497a68d
79 born p/g0>p/g0/l14 true mem=a52200620450 led=ac8ad16d438f
80 schedule p/g1 delegated 2 mem=9494da14cf82 led=789301899f10
81 schedule p nothing mem=9494da14cf82 led=789301899f10
82 spend p/g1>p/g1/l7 false mem=9494da14cf82 led=789301899f10
83 schedule p/g0 nothing mem=191feb65c772 led=789301899f10
84 close p/g0>p/g0/l14 true mem=191feb65c772 led=48fd7e4b525f
85 release p/g0>p/g0/l6 false mem=191feb65c772 led=48fd7e4b525f
86 schedule p/g0 nothing mem=6c33b8fbd67d led=48fd7e4b525f
87 spend p/g0>p/g0/l3 false mem=6c33b8fbd67d led=48fd7e4b525f
88 toggle p/g0>p/g0/l9 mem=6c33b8fbd67d led=48fd7e4b525f
89 mint true mem=6c33b8fbd67d led=48fd7e4b525f
90 release p/g1>p/g1/l8 false mem=6c33b8fbd67d led=48fd7e4b525f
91 born p/g1>p/g1/l15 true mem=6c33b8fbd67d led=f87f3bc30dfe
92 restart mem=6c33b8fbd67d led=f87f3bc30dfe
93 close p/g0>p/g0/l0 true mem=6c33b8fbd67d led=dda8e16cfd87
94 release p/g0>p/g0/l6 false mem=6c33b8fbd67d led=dda8e16cfd87
95 toggle p/g0>p/g0/l6 mem=6c33b8fbd67d led=dda8e16cfd87
96 close p/g1>p/g1/l1 true mem=6c33b8fbd67d led=dfe72589b4d3
97 mint true mem=6c33b8fbd67d led=dfe72589b4d3
98 toggle p>p/g1 mem=6c33b8fbd67d led=dfe72589b4d3
99 release p/g1>p/g1/l1 false mem=6c33b8fbd67d led=dfe72589b4d3
100 born p/g0>p/g0/l16 true mem=6c33b8fbd67d led=0fd4f5c3cad3
101 close p/g1>p/g1/l1 true mem=6c33b8fbd67d led=0fd4f5c3cad3
102 mint true mem=6c33b8fbd67d led=0fd4f5c3cad3
103 spend p/g1>p/g1/l8 false mem=6c33b8fbd67d led=0fd4f5c3cad3
104 toggle p/g0>p/g0/l6 mem=6c33b8fbd67d led=0fd4f5c3cad3
105 spend p/g1>p/g1/l7 false mem=6c33b8fbd67d led=0fd4f5c3cad3
106 close p/g1>p/g1/l15 true mem=6c33b8fbd67d led=eceaf6941b8e
107 schedule p nothing mem=6c33b8fbd67d led=eceaf6941b8e
108 restart mem=6c33b8fbd67d led=eceaf6941b8e
109 schedule p/g1 nothing mem=9216211a4eb0 led=eceaf6941b8e
110 schedule p nothing mem=9216211a4eb0 led=eceaf6941b8e
111 schedule p/g0 nothing mem=6b6c4c426593 led=eceaf6941b8e
112 schedule p nothing mem=6b6c4c426593 led=eceaf6941b8e
113 mint true mem=6b6c4c426593 led=eceaf6941b8e
114 release p/g1>p/g1/l7 false mem=6b6c4c426593 led=eceaf6941b8e
115 toggle p/g1>p/g1/l15 mem=6b6c4c426593 led=eceaf6941b8e
116 toggle p/g0>p/g0/l2 mem=6b6c4c426593 led=eceaf6941b8e
117 restart mem=6b6c4c426593 led=eceaf6941b8e
118 mint true mem=6b6c4c426593 led=eceaf6941b8e
119 schedule p nothing mem=6b6c4c426593 led=eceaf6941b8e
    """,
    """
0 mint true mem=8c132552e765 led=8abe4910624e
1 schedule p/g1 nothing mem=528b8c6e969a led=8abe4910624e
2 schedule p/g1 nothing mem=528b8c6e969a led=8abe4910624e
3 release p/g0>p/g0/l4 false mem=528b8c6e969a led=8abe4910624e
4 mint true mem=528b8c6e969a led=8abe4910624e
5 schedule p/g0 nothing mem=d4f3457d2185 led=8abe4910624e
6 release p/g1>p/g1/l3 false mem=d4f3457d2185 led=8abe4910624e
7 schedule p delegated 4 mem=a0a7d6ea2dd7 led=0eb5ee601232
8 toggle p/g1>p/g1/l6 mem=a0a7d6ea2dd7 led=0eb5ee601232
9 schedule p/g1 delegated 2 mem=0fda92e24bd8 led=75fc2ddb5fb0
10 schedule p/g1 nothing mem=0fda92e24bd8 led=75fc2ddb5fb0
11 born p/g0>p/g0/l7 true mem=0fda92e24bd8 led=727a79d44351
12 mint true mem=0fda92e24bd8 led=727a79d44351
13 born p/g0>p/g0/l8 true mem=0fda92e24bd8 led=b2a14b2ebd2c
14 schedule p delegated 1 mem=8366f9bd33d3 led=239f154b965c
15 close p/g1>p/g1/l1 true mem=8366f9bd33d3 led=da8b2ee5188a
16 close p/g0>p/g0/l7 true mem=8366f9bd33d3 led=7d9adbb0cf19
17 schedule p nothing mem=8366f9bd33d3 led=7d9adbb0cf19
18 born p/g0>p/g0/l9 true mem=8366f9bd33d3 led=7d50ae666359
19 mint true mem=8366f9bd33d3 led=7d50ae666359
20 schedule p delegated 3 mem=ddb84217ceea led=c14c09964ccb
21 close p/g1>p/g1/l6 true mem=ddb84217ceea led=f2efef7214ce
22 mint true mem=ddb84217ceea led=f2efef7214ce
23 schedule p/g0 delegated 4 mem=4b531df445cf led=bb29d7ddaa68
24 close p/g1>p/g1/l2 true mem=4b531df445cf led=ef0c03ffb2c2
25 schedule p delegated 3 mem=cfeefb7da221 led=7aa928213303
26 close p/g0>p/g0/l0 true mem=cfeefb7da221 led=26f7e783cdae
27 mint true mem=cfeefb7da221 led=26f7e783cdae
28 toggle p>p/g0 mem=cfeefb7da221 led=26f7e783cdae
29 spend p/g0>p/g0/l4 true mem=cfeefb7da221 led=26f7e783cdae
30 toggle p/g0>p/g0/l7 mem=cfeefb7da221 led=26f7e783cdae
31 toggle p/g0>p/g0/l0 mem=cfeefb7da221 led=26f7e783cdae
32 restart mem=cfeefb7da221 led=26f7e783cdae
33 schedule p/g0 delegated 2 mem=f7bae4c16c17 led=d70d16afa134
34 mint true mem=f7bae4c16c17 led=d70d16afa134
35 born p/g0>p/g0/l10 true mem=f7bae4c16c17 led=8911e88e2ccc
36 mint true mem=f7bae4c16c17 led=8911e88e2ccc
37 toggle p/g1>p/g1/l6 mem=f7bae4c16c17 led=8911e88e2ccc
38 schedule p/g0 nothing mem=5b70c6df0678 led=8911e88e2ccc
39 toggle p/g0>p/g0/l8 mem=5b70c6df0678 led=8911e88e2ccc
40 release p/g1>p/g1/l6 false mem=5b70c6df0678 led=8911e88e2ccc
41 mint true mem=5b70c6df0678 led=8911e88e2ccc
42 toggle p/g0>p/g0/l4 mem=5b70c6df0678 led=8911e88e2ccc
43 schedule p/g0 nothing mem=b7f862a23759 led=8911e88e2ccc
44 close p/g1>p/g1/l6 true mem=b7f862a23759 led=8911e88e2ccc
45 restart mem=b7f862a23759 led=8911e88e2ccc
46 mint true mem=b7f862a23759 led=8911e88e2ccc
47 schedule p delegated 11 mem=b7b29ba74119 led=18c6bf737a9c
48 schedule p nothing mem=b7b29ba74119 led=18c6bf737a9c
49 toggle p>p/g1 mem=b7b29ba74119 led=18c6bf737a9c
50 schedule p/g0 nothing mem=b7b29ba74119 led=18c6bf737a9c
51 schedule p nothing mem=a0b2cdc63ceb led=18c6bf737a9c
52 close p/g0>p/g0/l9 true mem=a0b2cdc63ceb led=53ea5ef4f121
53 toggle p/g0>p/g0/l4 mem=a0b2cdc63ceb led=53ea5ef4f121
54 mint true mem=a0b2cdc63ceb led=53ea5ef4f121
55 close p/g0>p/g0/l10 true mem=a0b2cdc63ceb led=1d6035758d65
56 spend p/g1>p/g1/l6 false mem=a0b2cdc63ceb led=1d6035758d65
57 schedule p nothing mem=a0b2cdc63ceb led=1d6035758d65
58 born p/g0>p/g0/l11 true mem=a0b2cdc63ceb led=c79d3862f101
59 schedule p nothing mem=a0b2cdc63ceb led=c79d3862f101
60 born p/g1>p/g1/l12 true mem=a0b2cdc63ceb led=44ec3c506df5
61 mint true mem=a0b2cdc63ceb led=44ec3c506df5
62 release p/g1>p/g1/l2 true mem=a0b2cdc63ceb led=44ec3c506df5
63 schedule p/g1 nothing mem=f0ace1fb0cde led=44ec3c506df5
64 mint true mem=f0ace1fb0cde led=44ec3c506df5
65 born p/g0>p/g0/l13 true mem=f0ace1fb0cde led=bb6ffeb0d0d8
66 schedule p nothing mem=f0ace1fb0cde led=bb6ffeb0d0d8
67 mint true mem=f0ace1fb0cde led=bb6ffeb0d0d8
68 restart mem=f0ace1fb0cde led=bb6ffeb0d0d8
69 schedule p/g0 nothing mem=ef098b4360cb led=bb6ffeb0d0d8
70 schedule p nothing mem=ef098b4360cb led=bb6ffeb0d0d8
71 release p/g1>p/g1/l12 false mem=ef098b4360cb led=bb6ffeb0d0d8
72 toggle p/g1>p/g1/l5 mem=ef098b4360cb led=bb6ffeb0d0d8
73 schedule p nothing mem=ef098b4360cb led=bb6ffeb0d0d8
74 born p/g0>p/g0/l14 true mem=ef098b4360cb led=e1f4efe7eb4b
75 schedule p nothing mem=ef098b4360cb led=e1f4efe7eb4b
76 close p/g0>p/g0/l9 true mem=ef098b4360cb led=e1f4efe7eb4b
77 close p/g1>p/g1/l5 true mem=ef098b4360cb led=36da49720fed
78 schedule p/g0 nothing mem=31c27ea08972 led=36da49720fed
79 born p/g1>p/g1/l15 true mem=31c27ea08972 led=ab8651dc6fd1
80 mint true mem=31c27ea08972 led=ab8651dc6fd1
81 toggle p/g1>p/g1/l2 mem=31c27ea08972 led=ab8651dc6fd1
82 born p/g1>p/g1/l16 true mem=31c27ea08972 led=16994c464a26
83 born p/g1>p/g1/l17 true mem=31c27ea08972 led=93fcc8a51078
84 release p/g0>p/g0/l9 false mem=31c27ea08972 led=93fcc8a51078
85 schedule p/g0 nothing mem=31c27ea08972 led=93fcc8a51078
86 toggle p>p/g0 mem=31c27ea08972 led=93fcc8a51078
87 schedule p/g0 nothing mem=31c27ea08972 led=93fcc8a51078
88 schedule p/g1 delegated 4 mem=83039afeacf0 led=7bc05b834608
89 schedule p nothing mem=83039afeacf0 led=7bc05b834608
90 release p/g1>p/g1/l12 false mem=83039afeacf0 led=7bc05b834608
91 toggle p/g0>p/g0/l13 mem=83039afeacf0 led=7bc05b834608
92 schedule p/g0 nothing mem=d04748403db4 led=7bc05b834608
93 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
94 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
95 release p/g1>p/g1/l3 false mem=d04748403db4 led=7bc05b834608
96 release p/g0>p/g0/l9 false mem=d04748403db4 led=7bc05b834608
97 close p/g0>p/g0/l7 true mem=d04748403db4 led=7bc05b834608
98 mint true mem=d04748403db4 led=7bc05b834608
99 spend p/g0>p/g0/l14 false mem=d04748403db4 led=7bc05b834608
100 mint true mem=d04748403db4 led=7bc05b834608
101 spend p/g1>p/g1/l2 false mem=d04748403db4 led=7bc05b834608
102 toggle p/g0>p/g0/l0 mem=d04748403db4 led=7bc05b834608
103 schedule p/g0 nothing mem=d04748403db4 led=7bc05b834608
104 restart mem=d04748403db4 led=7bc05b834608
105 schedule p nothing mem=d04748403db4 led=7bc05b834608
106 spend p/g0>p/g0/l10 false mem=d04748403db4 led=7bc05b834608
107 toggle p/g1>p/g1/l5 mem=d04748403db4 led=7bc05b834608
108 mint true mem=d04748403db4 led=7bc05b834608
109 toggle p/g1>p/g1/l1 mem=d04748403db4 led=7bc05b834608
110 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
111 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
112 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
113 toggle p>p/g1 mem=d04748403db4 led=7bc05b834608
114 schedule p nothing mem=d04748403db4 led=7bc05b834608
115 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
116 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
117 spend p/g0>p/g0/l10 false mem=d04748403db4 led=7bc05b834608
118 schedule p/g1 nothing mem=d04748403db4 led=7bc05b834608
119 schedule p/g0 nothing mem=d04748403db4 led=7bc05b834608
    """,
    """
0 close p/g1>p/g1/l3 true mem=8c132552e765 led=ab3d734b606c
1 mint true mem=8c132552e765 led=ab3d734b606c
2 mint true mem=8c132552e765 led=ab3d734b606c
3 restart mem=8c132552e765 led=ab3d734b606c
4 toggle p/g1>p/g1/l2 mem=8c132552e765 led=ab3d734b606c
5 toggle p>p/g1 mem=8c132552e765 led=ab3d734b606c
6 schedule p/g0 nothing mem=e5e76ad1a77c led=ab3d734b606c
7 schedule p/g0 nothing mem=e5e76ad1a77c led=ab3d734b606c
8 schedule p delegated 4 mem=9a62073721a0 led=1d5a98d0e6c6
9 mint true mem=9a62073721a0 led=1d5a98d0e6c6
10 mint true mem=9a62073721a0 led=1d5a98d0e6c6
11 schedule p/g1 nothing mem=8468024dd67b led=1d5a98d0e6c6
12 restart mem=8468024dd67b led=1d5a98d0e6c6
13 spend p/g0>p/g0/l0 false mem=8468024dd67b led=1d5a98d0e6c6
14 release p/g0>p/g0/l0 false mem=8468024dd67b led=1d5a98d0e6c6
15 mint true mem=8468024dd67b led=1d5a98d0e6c6
16 schedule p/g1 nothing mem=8468024dd67b led=1d5a98d0e6c6
17 schedule p delegated 8 mem=bd926542f82a led=df1367ed94cc
18 restart mem=bd926542f82a led=df1367ed94cc
19 restart mem=bd926542f82a led=df1367ed94cc
20 toggle p/g1>p/g1/l1 mem=bd926542f82a led=df1367ed94cc
21 restart mem=bd926542f82a led=df1367ed94cc
22 born p/g1>p/g1/l5 true mem=bd926542f82a led=c7edb51af5eb
23 schedule p/g0 nothing mem=bd926542f82a led=c7edb51af5eb
24 schedule p nothing mem=bd926542f82a led=c7edb51af5eb
25 spend p/g1>p/g1/l4 false mem=bd926542f82a led=c7edb51af5eb
26 schedule p/g0 nothing mem=bd926542f82a led=c7edb51af5eb
27 restart mem=bd926542f82a led=c7edb51af5eb
28 mint true mem=bd926542f82a led=c7edb51af5eb
29 born p/g0>p/g0/l6 true mem=bd926542f82a led=1eba78df7855
30 schedule p/g1 nothing mem=949428938e14 led=1eba78df7855
31 born p/g1>p/g1/l7 true mem=949428938e14 led=283c971a1aa3
32 toggle p/g0>p/g0/l6 mem=949428938e14 led=283c971a1aa3
33 release p/g1>p/g1/l7 false mem=949428938e14 led=283c971a1aa3
34 mint true mem=949428938e14 led=283c971a1aa3
35 schedule p/g0 nothing mem=da85e944896f led=283c971a1aa3
36 schedule p/g1 nothing mem=fbcc9e514587 led=283c971a1aa3
37 schedule p/g0 nothing mem=fbcc9e514587 led=283c971a1aa3
38 close p/g1>p/g1/l7 true mem=fbcc9e514587 led=da678650e8c6
39 born p/g1>p/g1/l8 true mem=fbcc9e514587 led=15e76ef00b85
40 restart mem=fbcc9e514587 led=15e76ef00b85
41 toggle p>p/g0 mem=fbcc9e514587 led=15e76ef00b85
42 restart mem=fbcc9e514587 led=15e76ef00b85
43 spend p/g1>p/g1/l8 false mem=fbcc9e514587 led=15e76ef00b85
44 schedule p/g1 nothing mem=84cb1d08fe0e led=15e76ef00b85
45 mint true mem=84cb1d08fe0e led=15e76ef00b85
46 mint true mem=84cb1d08fe0e led=15e76ef00b85
47 toggle p/g1>p/g1/l3 mem=84cb1d08fe0e led=15e76ef00b85
48 spend p/g1>p/g1/l1 false mem=84cb1d08fe0e led=15e76ef00b85
49 spend p/g0>p/g0/l6 false mem=84cb1d08fe0e led=15e76ef00b85
50 release p/g1>p/g1/l5 false mem=84cb1d08fe0e led=15e76ef00b85
51 release p/g1>p/g1/l8 false mem=84cb1d08fe0e led=15e76ef00b85
52 schedule p/g1 nothing mem=84cb1d08fe0e led=15e76ef00b85
53 close p/g1>p/g1/l8 true mem=84cb1d08fe0e led=748fe3e5361e
54 toggle p/g1>p/g1/l4 mem=84cb1d08fe0e led=748fe3e5361e
55 mint true mem=84cb1d08fe0e led=748fe3e5361e
56 toggle p/g1>p/g1/l7 mem=84cb1d08fe0e led=748fe3e5361e
57 schedule p nothing mem=20704f628734 led=748fe3e5361e
58 restart mem=20704f628734 led=748fe3e5361e
59 mint true mem=20704f628734 led=748fe3e5361e
60 restart mem=20704f628734 led=748fe3e5361e
61 schedule p/g1 nothing mem=74a2e59793a4 led=748fe3e5361e
62 schedule p nothing mem=74a2e59793a4 led=748fe3e5361e
63 toggle p/g1>p/g1/l1 mem=74a2e59793a4 led=748fe3e5361e
64 born p/g0>p/g0/l9 true mem=74a2e59793a4 led=97422bde8bf1
65 schedule p nothing mem=74a2e59793a4 led=97422bde8bf1
66 schedule p nothing mem=74a2e59793a4 led=97422bde8bf1
67 release p/g0>p/g0/l9 false mem=74a2e59793a4 led=97422bde8bf1
68 schedule p nothing mem=74a2e59793a4 led=97422bde8bf1
69 schedule p/g1 nothing mem=6cd47057d7a7 led=97422bde8bf1
70 spend p/g0>p/g0/l6 false mem=6cd47057d7a7 led=97422bde8bf1
71 schedule p/g1 nothing mem=6cd47057d7a7 led=97422bde8bf1
72 schedule p nothing mem=6cd47057d7a7 led=97422bde8bf1
73 schedule p nothing mem=6cd47057d7a7 led=97422bde8bf1
74 toggle p/g1>p/g1/l1 mem=6cd47057d7a7 led=97422bde8bf1
75 spend p/g1>p/g1/l2 false mem=6cd47057d7a7 led=97422bde8bf1
76 schedule p/g1 nothing mem=74a2e59793a4 led=97422bde8bf1
77 mint true mem=74a2e59793a4 led=97422bde8bf1
78 schedule p nothing mem=74a2e59793a4 led=97422bde8bf1
79 release p/g1>p/g1/l5 false mem=74a2e59793a4 led=97422bde8bf1
80 toggle p/g1>p/g1/l4 mem=74a2e59793a4 led=97422bde8bf1
81 schedule p nothing mem=74a2e59793a4 led=97422bde8bf1
82 schedule p/g0 delegated 4 mem=5b5ae82f00e3 led=b51f8f8c83f5
83 mint true mem=5b5ae82f00e3 led=b51f8f8c83f5
84 mint true mem=5b5ae82f00e3 led=b51f8f8c83f5
85 mint true mem=5b5ae82f00e3 led=b51f8f8c83f5
86 spend p/g1>p/g1/l7 false mem=5b5ae82f00e3 led=b51f8f8c83f5
87 schedule p nothing mem=5b5ae82f00e3 led=b51f8f8c83f5
88 close p/g1>p/g1/l4 true mem=5b5ae82f00e3 led=2c6d602ca88a
89 spend p/g1>p/g1/l4 false mem=5b5ae82f00e3 led=2c6d602ca88a
90 spend p/g1>p/g1/l5 false mem=5b5ae82f00e3 led=2c6d602ca88a
91 close p/g1>p/g1/l4 true mem=5b5ae82f00e3 led=2c6d602ca88a
92 release p/g1>p/g1/l4 false mem=5b5ae82f00e3 led=2c6d602ca88a
93 schedule p/g1 nothing mem=e58396e43753 led=2c6d602ca88a
94 restart mem=e58396e43753 led=2c6d602ca88a
95 release p/g1>p/g1/l5 false mem=e58396e43753 led=2c6d602ca88a
96 schedule p nothing mem=e58396e43753 led=2c6d602ca88a
97 toggle p/g1>p/g1/l8 mem=e58396e43753 led=2c6d602ca88a
98 mint true mem=e58396e43753 led=2c6d602ca88a
99 schedule p/g0 nothing mem=e58396e43753 led=2c6d602ca88a
100 toggle p/g0>p/g0/l6 mem=e58396e43753 led=2c6d602ca88a
101 schedule p nothing mem=e58396e43753 led=2c6d602ca88a
102 toggle p>p/g0 mem=e58396e43753 led=2c6d602ca88a
103 close p/g1>p/g1/l4 true mem=e58396e43753 led=2c6d602ca88a
104 mint true mem=e58396e43753 led=2c6d602ca88a
105 toggle p/g1>p/g1/l7 mem=e58396e43753 led=2c6d602ca88a
106 spend p/g1>p/g1/l5 false mem=e58396e43753 led=2c6d602ca88a
107 mint true mem=e58396e43753 led=2c6d602ca88a
108 schedule p/g0 delegated 6 mem=f64007d1b641 led=b6cf54432c09
109 toggle p/g1>p/g1/l4 mem=f64007d1b641 led=b6cf54432c09
110 schedule p nothing mem=f64007d1b641 led=b6cf54432c09
111 schedule p nothing mem=f64007d1b641 led=b6cf54432c09
112 toggle p/g0>p/g0/l9 mem=f64007d1b641 led=b6cf54432c09
113 toggle p/g1>p/g1/l3 mem=f64007d1b641 led=b6cf54432c09
114 schedule p/g0 nothing mem=f64007d1b641 led=b6cf54432c09
115 restart mem=f64007d1b641 led=b6cf54432c09
116 spend p/g1>p/g1/l5 false mem=f64007d1b641 led=b6cf54432c09
117 spend p/g1>p/g1/l1 false mem=f64007d1b641 led=b6cf54432c09
118 schedule p/g0 nothing mem=f64007d1b641 led=b6cf54432c09
119 schedule p nothing mem=f64007d1b641 led=b6cf54432c09
    """,
    """
0 toggle p/g0>p/g0/l2 mem=8c132552e765 led=6a1d208dc93d
1 spend p/g1>p/g1/l1 false mem=8c132552e765 led=6a1d208dc93d
2 schedule p/g0 nothing mem=620a46a1186d led=6a1d208dc93d
3 schedule p/g0 nothing mem=620a46a1186d led=6a1d208dc93d
4 schedule p nothing mem=12896cbfe86c led=6a1d208dc93d
5 release p/g0>p/g0/l0 false mem=12896cbfe86c led=6a1d208dc93d
6 release p/g0>p/g0/l2 false mem=12896cbfe86c led=6a1d208dc93d
7 release p/g0>p/g0/l2 false mem=12896cbfe86c led=6a1d208dc93d
8 restart mem=12896cbfe86c led=6a1d208dc93d
9 schedule p nothing mem=12896cbfe86c led=6a1d208dc93d
10 born p/g1>p/g1/l4 true mem=12896cbfe86c led=bed21afe8fe8
11 schedule p/g1 nothing mem=4b70276aec1e led=bed21afe8fe8
12 mint true mem=4b70276aec1e led=bed21afe8fe8
13 toggle p/g1>p/g1/l1 mem=4b70276aec1e led=bed21afe8fe8
14 schedule p delegated 3 mem=2846c8f2f4b5 led=fa081df92bdc
15 born p/g0>p/g0/l5 true mem=2846c8f2f4b5 led=ee3134c49804
16 schedule p/g0 delegated 2 mem=dd04669eb19a led=2ee8f5cc2a79
17 schedule p/g1 delegated 2 mem=e6a91edbd0f0 led=5b6a282fe885
18 born p/g0>p/g0/l6 true mem=e6a91edbd0f0 led=dd8ca2a9dcc7
19 schedule p nothing mem=e6a91edbd0f0 led=dd8ca2a9dcc7
20 schedule p/g1 nothing mem=e6a91edbd0f0 led=dd8ca2a9dcc7
21 spend p/g0>p/g0/l3 false mem=e6a91edbd0f0 led=dd8ca2a9dcc7
22 schedule p/g1 nothing mem=e6a91edbd0f0 led=dd8ca2a9dcc7
23 restart mem=e6a91edbd0f0 led=dd8ca2a9dcc7
24 schedule p/g1 nothing mem=e6a91edbd0f0 led=dd8ca2a9dcc7
25 schedule p/g0 nothing mem=786b7401bb9c led=dd8ca2a9dcc7
26 toggle p/g0>p/g0/l2 mem=786b7401bb9c led=dd8ca2a9dcc7
27 release p/g0>p/g0/l2 true mem=786b7401bb9c led=dd8ca2a9dcc7
28 mint true mem=786b7401bb9c led=dd8ca2a9dcc7
29 toggle p/g1>p/g1/l1 mem=786b7401bb9c led=dd8ca2a9dcc7
30 born p/g0>p/g0/l7 true mem=786b7401bb9c led=1b11e0a65274
31 spend p/g0>p/g0/l2 false mem=786b7401bb9c led=1b11e0a65274
32 born p/g1>p/g1/l8 true mem=786b7401bb9c led=b5e2a2160b42
33 born p/g1>p/g1/l9 true mem=786b7401bb9c led=31f0c3d05a10
34 toggle p/g1>p/g1/l4 mem=786b7401bb9c led=31f0c3d05a10
35 spend p/g1>p/g1/l9 false mem=786b7401bb9c led=31f0c3d05a10
36 schedule p/g1 nothing mem=07dbee87a600 led=31f0c3d05a10
37 schedule p/g1 nothing mem=07dbee87a600 led=31f0c3d05a10
38 spend p/g0>p/g0/l3 false mem=07dbee87a600 led=31f0c3d05a10
39 schedule p/g1 nothing mem=07dbee87a600 led=31f0c3d05a10
40 schedule p delegated 1 mem=6b8c21c96b87 led=a21c7d1fd29b
41 mint true mem=6b8c21c96b87 led=a21c7d1fd29b
42 schedule p delegated 1 mem=3b96fef81fda led=b79cbdaf8cdf
43 schedule p nothing mem=3b96fef81fda led=b79cbdaf8cdf
44 release p/g0>p/g0/l2 false mem=3b96fef81fda led=b79cbdaf8cdf
45 schedule p nothing mem=3b96fef81fda led=b79cbdaf8cdf
46 close p/g0>p/g0/l3 true mem=3b96fef81fda led=cb8564a9b9fd
47 schedule p nothing mem=3b96fef81fda led=cb8564a9b9fd
48 schedule p nothing mem=3b96fef81fda led=cb8564a9b9fd
49 restart mem=3b96fef81fda led=cb8564a9b9fd
50 spend p/g0>p/g0/l6 false mem=3b96fef81fda led=cb8564a9b9fd
51 schedule p/g0 delegated 2 mem=f03e84608173 led=5f97bfe5a88d
52 born p/g0>p/g0/l10 true mem=f03e84608173 led=13873a05a705
53 schedule p/g0 nothing mem=76324a55e3de led=13873a05a705
54 spend p/g0>p/g0/l10 false mem=76324a55e3de led=13873a05a705
55 mint true mem=76324a55e3de led=13873a05a705
56 close p/g0>p/g0/l7 true mem=76324a55e3de led=f41146e71437
57 schedule p delegated 2 mem=a0c95162f897 led=988fab0a6fef
58 mint true mem=a0c95162f897 led=988fab0a6fef
59 toggle p>p/g1 mem=a0c95162f897 led=988fab0a6fef
60 mint true mem=a0c95162f897 led=988fab0a6fef
61 schedule p/g0 delegated 2 mem=8682bf16cc9b led=516e449251d3
62 restart mem=8682bf16cc9b led=516e449251d3
63 restart mem=8682bf16cc9b led=516e449251d3
64 mint true mem=8682bf16cc9b led=516e449251d3
65 toggle p/g0>p/g0/l10 mem=8682bf16cc9b led=516e449251d3
66 born p/g0>p/g0/l11 true mem=8682bf16cc9b led=cfaddf7f2e07
67 schedule p/g1 delegated 3 mem=7882ac590249 led=cc7226a6daad
68 schedule p delegated 4 mem=77c0e2a8d987 led=4179503b5ff8
69 toggle p/g0>p/g0/l3 mem=77c0e2a8d987 led=4179503b5ff8
70 schedule p/g0 delegated 8 mem=e566e627e810 led=f883645a9d87
71 toggle p>p/g1 mem=e566e627e810 led=f883645a9d87
72 restart mem=e566e627e810 led=f883645a9d87
73 schedule p nothing mem=0de969afcdfd led=f883645a9d87
74 toggle p>p/g1 mem=0de969afcdfd led=f883645a9d87
75 mint true mem=0de969afcdfd led=f883645a9d87
76 born p/g0>p/g0/l12 true mem=0de969afcdfd led=2eb683d773f8
77 mint true mem=0de969afcdfd led=2eb683d773f8
78 schedule p/g0 nothing mem=0a0377837012 led=2eb683d773f8
79 toggle p/g0>p/g0/l3 mem=0a0377837012 led=2eb683d773f8
80 schedule p/g0 nothing mem=0a0377837012 led=2eb683d773f8
81 toggle p/g0>p/g0/l11 mem=0a0377837012 led=2eb683d773f8
82 mint true mem=0a0377837012 led=2eb683d773f8
83 release p/g0>p/g0/l0 false mem=0a0377837012 led=2eb683d773f8
84 toggle p/g1>p/g1/l8 mem=0a0377837012 led=2eb683d773f8
85 born p/g1>p/g1/l13 true mem=0a0377837012 led=b2a93a96c6d1
86 schedule p/g1 nothing mem=61ff80127b9b led=b2a93a96c6d1
87 schedule p/g0 nothing mem=42e120497cad led=b2a93a96c6d1
88 schedule p delegated 5 mem=62632b2e55a1 led=3c1a04966758
89 toggle p/g0>p/g0/l3 mem=62632b2e55a1 led=3c1a04966758
90 spend p/g1>p/g1/l9 true mem=62632b2e55a1 led=3c1a04966758
91 close p/g1>p/g1/l8 true mem=62632b2e55a1 led=37f4df849f01
92 born p/g1>p/g1/l14 true mem=62632b2e55a1 led=ed98e43abbab
93 schedule p nothing mem=62632b2e55a1 led=ed98e43abbab
94 spend p/g1>p/g1/l14 false mem=62632b2e55a1 led=ed98e43abbab
95 born p/g0>p/g0/l15 true mem=62632b2e55a1 led=b6cf2855ba8c
96 mint true mem=62632b2e55a1 led=b6cf2855ba8c
97 toggle p>p/g1 mem=62632b2e55a1 led=b6cf2855ba8c
98 schedule p/g1 nothing mem=f807e3f707c6 led=b6cf2855ba8c
99 schedule p delegated 3 mem=deba187b1872 led=8cfea97190c8
100 mint true mem=deba187b1872 led=8cfea97190c8
101 spend p/g0>p/g0/l0 false mem=deba187b1872 led=8cfea97190c8
102 mint true mem=deba187b1872 led=8cfea97190c8
103 schedule p/g0 delegated 9 mem=162b054efeed led=de74d52bd3e1
104 toggle p/g0>p/g0/l11 mem=162b054efeed led=de74d52bd3e1
105 schedule p delegated 3 mem=2c988020714a led=68c7a1585d3f
106 schedule p nothing mem=2c988020714a led=68c7a1585d3f
107 restart mem=2c988020714a led=68c7a1585d3f
108 schedule p/g1 delegated 6 mem=01b76f3fb1b7 led=c958103f11af
109 restart mem=01b76f3fb1b7 led=c958103f11af
110 schedule p/g1 nothing mem=01b76f3fb1b7 led=c958103f11af
111 close p/g1>p/g1/l1 true mem=01b76f3fb1b7 led=dd47ff3d2af4
112 born p/g0>p/g0/l16 true mem=01b76f3fb1b7 led=dfdb0db2959c
113 release p/g0>p/g0/l3 false mem=01b76f3fb1b7 led=dfdb0db2959c
114 schedule p/g1 nothing mem=61cb349d471a led=dfdb0db2959c
115 schedule p nothing mem=61cb349d471a led=dfdb0db2959c
116 toggle p/g1>p/g1/l4 mem=61cb349d471a led=dfdb0db2959c
117 schedule p nothing mem=61cb349d471a led=dfdb0db2959c
118 toggle p/g0>p/g0/l3 mem=61cb349d471a led=dfdb0db2959c
119 close p/g1>p/g1/l13 true mem=61cb349d471a led=72252b1ea5dc
    """,
    """
0 restart mem=8c132552e765 led=18a92c07c5a0
1 restart mem=8c132552e765 led=18a92c07c5a0
2 mint true mem=8c132552e765 led=18a92c07c5a0
3 schedule p/g1 nothing mem=40e46143cc77 led=18a92c07c5a0
4 toggle p/g0>p/g0/l1 mem=40e46143cc77 led=18a92c07c5a0
5 restart mem=40e46143cc77 led=18a92c07c5a0
6 schedule p/g1 nothing mem=40e46143cc77 led=18a92c07c5a0
7 restart mem=40e46143cc77 led=18a92c07c5a0
8 spend p/g0>p/g0/l1 false mem=40e46143cc77 led=18a92c07c5a0
9 schedule p delegated 4 mem=ae0c46f00401 led=b6f75dfd661d
10 schedule p nothing mem=ae0c46f00401 led=b6f75dfd661d
11 mint true mem=ae0c46f00401 led=b6f75dfd661d
12 mint true mem=ae0c46f00401 led=b6f75dfd661d
13 schedule p/g0 delegated 1 mem=af0d67c56978 led=ffe9b1969f2a
14 schedule p/g1 delegated 3 mem=bbfccce65929 led=428ffaefa77d
15 close p/g1>p/g1/l3 true mem=bbfccce65929 led=04e2930368c0
16 schedule p delegated 7 mem=2e772c11471e led=f6b6d952fff3
17 schedule p/g0 delegated 3 mem=240119ad27a2 led=ad31fa8f5bf9
18 mint true mem=240119ad27a2 led=ad31fa8f5bf9
19 restart mem=240119ad27a2 led=ad31fa8f5bf9
20 toggle p/g1>p/g1/l2 mem=240119ad27a2 led=ad31fa8f5bf9
21 schedule p/g0 nothing mem=240119ad27a2 led=ad31fa8f5bf9
22 schedule p delegated 2 mem=566403ddf8fb led=4debdda2a417
23 schedule p nothing mem=566403ddf8fb led=4debdda2a417
24 toggle p/g0>p/g0/l1 mem=566403ddf8fb led=4debdda2a417
25 schedule p/g0 nothing mem=547f46499ae2 led=4debdda2a417
26 schedule p/g0 nothing mem=547f46499ae2 led=4debdda2a417
27 schedule p/g0 nothing mem=547f46499ae2 led=4debdda2a417
28 born p/g1>p/g1/l4 true mem=547f46499ae2 led=c77008b70e4d
29 close p/g1>p/g1/l4 true mem=547f46499ae2 led=472ee7e7c994
30 schedule p/g1 delegated 6 mem=69a3b704eb31 led=ff6e6fc2e895
31 schedule p/g1 nothing mem=69a3b704eb31 led=ff6e6fc2e895
32 mint true mem=69a3b704eb31 led=ff6e6fc2e895
33 close p/g0>p/g0/l0 true mem=69a3b704eb31 led=eb852c7d965d
34 schedule p/g1 nothing mem=69a3b704eb31 led=eb852c7d965d
35 born p/g1>p/g1/l5 true mem=69a3b704eb31 led=6c64041bf440
36 schedule p/g0 nothing mem=78821c0a6896 led=6c64041bf440
37 schedule p delegated 1 mem=593e5705c7c4 led=52355d3b83a7
38 born p/g0>p/g0/l6 true mem=593e5705c7c4 led=895485e85152
39 close p/g1>p/g1/l5 true mem=593e5705c7c4 led=88d28e6c521c
40 restart mem=593e5705c7c4 led=88d28e6c521c
41 schedule p nothing mem=593e5705c7c4 led=88d28e6c521c
42 restart mem=593e5705c7c4 led=88d28e6c521c
43 schedule p/g0 delegated 1 mem=1d9ac27cd6d8 led=64f7e11e3bfc
44 mint true mem=1d9ac27cd6d8 led=64f7e11e3bfc
45 schedule p/g1 nothing mem=1d9ac27cd6d8 led=64f7e11e3bfc
46 schedule p/g0 nothing mem=1d9ac27cd6d8 led=64f7e11e3bfc
47 schedule p/g0 nothing mem=1d9ac27cd6d8 led=64f7e11e3bfc
48 schedule p/g0 nothing mem=1d9ac27cd6d8 led=64f7e11e3bfc
49 schedule p/g0 nothing mem=1d9ac27cd6d8 led=64f7e11e3bfc
50 spend p/g1>p/g1/l3 true mem=1d9ac27cd6d8 led=64f7e11e3bfc
51 mint true mem=1d9ac27cd6d8 led=64f7e11e3bfc
52 close p/g1>p/g1/l3 true mem=1d9ac27cd6d8 led=64f7e11e3bfc
53 mint true mem=1d9ac27cd6d8 led=64f7e11e3bfc
54 schedule p delegated 15 mem=7723bf409189 led=39e1cabebcbf
55 close p/g1>p/g1/l3 true mem=7723bf409189 led=39e1cabebcbf
56 release p/g0>p/g0/l1 true mem=7723bf409189 led=39e1cabebcbf
57 schedule p/g1 nothing mem=7723bf409189 led=39e1cabebcbf
58 release p/g1>p/g1/l2 true mem=7723bf409189 led=39e1cabebcbf
59 schedule p/g1 delegated 1 mem=21fdff8ce396 led=26d0b83688e3
60 schedule p/g1 nothing mem=21fdff8ce396 led=26d0b83688e3
61 release p/g0>p/g0/l0 true mem=21fdff8ce396 led=26d0b83688e3
62 schedule p nothing mem=21fdff8ce396 led=26d0b83688e3
63 spend p/g0>p/g0/l1 false mem=21fdff8ce396 led=26d0b83688e3
64 restart mem=21fdff8ce396 led=26d0b83688e3
65 restart mem=21fdff8ce396 led=26d0b83688e3
66 close p/g0>p/g0/l0 true mem=21fdff8ce396 led=26d0b83688e3
67 restart mem=21fdff8ce396 led=26d0b83688e3
68 schedule p nothing mem=21fdff8ce396 led=26d0b83688e3
69 restart mem=21fdff8ce396 led=26d0b83688e3
70 mint true mem=21fdff8ce396 led=26d0b83688e3
71 mint true mem=21fdff8ce396 led=26d0b83688e3
72 schedule p/g1 nothing mem=21fdff8ce396 led=26d0b83688e3
73 schedule p/g0 delegated 8 mem=9ab02a5e259b led=6e98ac33ae58
74 close p/g1>p/g1/l3 true mem=9ab02a5e259b led=6e98ac33ae58
75 mint true mem=9ab02a5e259b led=6e98ac33ae58
76 close p/g0>p/g0/l0 true mem=9ab02a5e259b led=6e98ac33ae58
77 schedule p/g1 nothing mem=9ab02a5e259b led=6e98ac33ae58
78 schedule p/g1 nothing mem=9ab02a5e259b led=6e98ac33ae58
79 spend p/g0>p/g0/l0 false mem=9ab02a5e259b led=6e98ac33ae58
80 schedule p delegated 9 mem=53c7d6c45db9 led=2c83c91c646e
81 spend p/g0>p/g0/l6 true mem=53c7d6c45db9 led=2c83c91c646e
82 toggle p/g0>p/g0/l0 mem=53c7d6c45db9 led=2c83c91c646e
83 schedule p/g1 nothing mem=53c7d6c45db9 led=2c83c91c646e
84 toggle p/g0>p/g0/l1 mem=53c7d6c45db9 led=2c83c91c646e
85 schedule p nothing mem=53c7d6c45db9 led=2c83c91c646e
86 mint true mem=53c7d6c45db9 led=2c83c91c646e
87 spend p/g0>p/g0/l1 true mem=53c7d6c45db9 led=2c83c91c646e
88 schedule p delegated 3 mem=be0767d83cd0 led=0469d6b791ca
89 schedule p nothing mem=be0767d83cd0 led=0469d6b791ca
90 schedule p/g1 nothing mem=be0767d83cd0 led=0469d6b791ca
91 schedule p nothing mem=be0767d83cd0 led=0469d6b791ca
92 schedule p nothing mem=be0767d83cd0 led=0469d6b791ca
93 restart mem=be0767d83cd0 led=0469d6b791ca
94 spend p/g1>p/g1/l5 false mem=be0767d83cd0 led=0469d6b791ca
95 release p/g0>p/g0/l6 true mem=be0767d83cd0 led=0469d6b791ca
96 schedule p/g0 delegated 2 mem=05fd402b7e39 led=551f0c9ace21
97 restart mem=05fd402b7e39 led=551f0c9ace21
98 toggle p/g0>p/g0/l6 mem=05fd402b7e39 led=551f0c9ace21
99 spend p/g1>p/g1/l3 true mem=05fd402b7e39 led=551f0c9ace21
100 release p/g1>p/g1/l2 true mem=05fd402b7e39 led=551f0c9ace21
101 toggle p/g0>p/g0/l6 mem=05fd402b7e39 led=551f0c9ace21
102 schedule p/g0 nothing mem=05fd402b7e39 led=551f0c9ace21
103 toggle p>p/g0 mem=05fd402b7e39 led=551f0c9ace21
104 mint true mem=05fd402b7e39 led=551f0c9ace21
105 born p/g0>p/g0/l7 true mem=05fd402b7e39 led=fd3dd5e5e157
106 schedule p delegated 6 mem=850f8b238993 led=c5c9b54e6af9
107 schedule p/g1 delegated 6 mem=9eff36b262db led=ec4d90c14acb
108 schedule p nothing mem=9eff36b262db led=ec4d90c14acb
109 spend p/g0>p/g0/l1 true mem=9eff36b262db led=ec4d90c14acb
110 born p/g0>p/g0/l8 true mem=9eff36b262db led=c1cfb4a049b2
111 schedule p/g1 nothing mem=9eff36b262db led=c1cfb4a049b2
112 schedule p/g0 delegated 4 mem=4db644406561 led=934e4a76299f
113 schedule p/g0 nothing mem=4db644406561 led=934e4a76299f
114 restart mem=4db644406561 led=934e4a76299f
115 release p/g1>p/g1/l2 true mem=4db644406561 led=934e4a76299f
116 schedule p/g1 delegated 1 mem=1e19203995c3 led=eaee7b88f37c
117 close p/g0>p/g0/l0 true mem=1e19203995c3 led=eaee7b88f37c
118 schedule p/g1 nothing mem=1e19203995c3 led=eaee7b88f37c
119 schedule p/g0 nothing mem=1e19203995c3 led=eaee7b88f37c
    """,
    """
0 schedule p nothing mem=e921c79e250b led=56b94be587b4
1 schedule p/g0 nothing mem=9bcf840a9808 led=56b94be587b4
2 schedule p nothing mem=9bcf840a9808 led=56b94be587b4
3 mint true mem=9bcf840a9808 led=56b94be587b4
4 spend p/g0>p/g0/l2 false mem=9bcf840a9808 led=56b94be587b4
5 toggle p/g0>p/g0/l1 mem=9bcf840a9808 led=56b94be587b4
6 mint true mem=9bcf840a9808 led=56b94be587b4
7 schedule p/g1 nothing mem=9bcf840a9808 led=56b94be587b4
8 schedule p/g0 nothing mem=20d2571a1181 led=56b94be587b4
9 restart mem=20d2571a1181 led=56b94be587b4
10 restart mem=20d2571a1181 led=56b94be587b4
11 schedule p/g1 nothing mem=20d2571a1181 led=56b94be587b4
12 schedule p/g0 nothing mem=20d2571a1181 led=56b94be587b4
13 close p/g0>p/g0/l3 true mem=20d2571a1181 led=0be586d85e1a
14 schedule p delegated 5 mem=431817fb1be7 led=a5dba1cbd4c6
15 toggle p>p/g1 mem=431817fb1be7 led=a5dba1cbd4c6
16 mint true mem=431817fb1be7 led=a5dba1cbd4c6
17 release p/g0>p/g0/l6 false mem=431817fb1be7 led=a5dba1cbd4c6
18 schedule p delegated 1 mem=3c56cb6022e3 led=1923ff01089b
19 mint true mem=3c56cb6022e3 led=1923ff01089b
20 schedule p/g0 delegated 7 mem=e011ee3ac2c7 led=ee2725c3063d
21 schedule p delegated 2 mem=9fc4950816b4 led=e2ca92a01974
22 spend p/g0>p/g0/l4 false mem=9fc4950816b4 led=e2ca92a01974
23 toggle p/g0>p/g0/l1 mem=9fc4950816b4 led=e2ca92a01974
24 mint true mem=9fc4950816b4 led=e2ca92a01974
25 schedule p delegated 3 mem=4a44de1e8bc8 led=d1aa3a5a5c88
26 toggle p/g0>p/g0/l1 mem=4a44de1e8bc8 led=d1aa3a5a5c88
27 spend p/g0>p/g0/l3 false mem=4a44de1e8bc8 led=d1aa3a5a5c88
28 spend p/g0>p/g0/l0 true mem=4a44de1e8bc8 led=d1aa3a5a5c88
29 schedule p/g0 delegated 3 mem=42ac967dfa4f led=902f3668ee38
30 schedule p/g1 nothing mem=42ac967dfa4f led=902f3668ee38
31 schedule p/g1 nothing mem=42ac967dfa4f led=902f3668ee38
32 mint true mem=42ac967dfa4f led=902f3668ee38
33 born p/g1>p/g1/l7 true mem=42ac967dfa4f led=f4f5d37be173
34 toggle p/g0>p/g0/l4 mem=42ac967dfa4f led=f4f5d37be173
35 close p/g0>p/g0/l5 true mem=42ac967dfa4f led=92866cf85854
36 schedule p delegated 1 mem=01db9c8884c0 led=4c547a707736
37 schedule p/g0 delegated 4 mem=7fec582fa5f3 led=c68a014d76cf
38 schedule p/g0 nothing mem=7fec582fa5f3 led=c68a014d76cf
39 release p/g0>p/g0/l5 false mem=7fec582fa5f3 led=c68a014d76cf
40 born p/g1>p/g1/l8 true mem=7fec582fa5f3 led=35ea60422b39
41 spend p/g0>p/g0/l5 false mem=7fec582fa5f3 led=35ea60422b39
42 spend p/g0>p/g0/l4 true mem=7fec582fa5f3 led=35ea60422b39
43 spend p/g1>p/g1/l8 false mem=7fec582fa5f3 led=35ea60422b39
44 born p/g1>p/g1/l9 true mem=7fec582fa5f3 led=830b1430f631
45 spend p/g1>p/g1/l7 false mem=7fec582fa5f3 led=830b1430f631
46 close p/g0>p/g0/l1 true mem=7fec582fa5f3 led=9536d2efbbdb
47 toggle p/g0>p/g0/l6 mem=7fec582fa5f3 led=9536d2efbbdb
48 mint true mem=7fec582fa5f3 led=9536d2efbbdb
49 schedule p delegated 2 mem=d68b41f63262 led=548339064854
50 schedule p nothing mem=d68b41f63262 led=548339064854
51 toggle p/g0>p/g0/l4 mem=d68b41f63262 led=548339064854
52 mint true mem=d68b41f63262 led=548339064854
53 schedule p/g1 delegated 4 mem=fb08b2af7d4f led=918dc0836a9c
54 mint true mem=fb08b2af7d4f led=918dc0836a9c
55 schedule p/g1 nothing mem=fb08b2af7d4f led=918dc0836a9c
56 close p/g0>p/g0/l6 true mem=fb08b2af7d4f led=8a3be3aa5620
57 toggle p/g0>p/g0/l0 mem=fb08b2af7d4f led=8a3be3aa5620
58 toggle p/g1>p/g1/l8 mem=fb08b2af7d4f led=8a3be3aa5620
59 toggle p/g1>p/g1/l8 mem=fb08b2af7d4f led=8a3be3aa5620
60 release p/g0>p/g0/l3 false mem=fb08b2af7d4f led=8a3be3aa5620
61 release p/g1>p/g1/l8 true mem=fb08b2af7d4f led=8a3be3aa5620
62 toggle p>p/g1 mem=fb08b2af7d4f led=8a3be3aa5620
63 toggle p/g0>p/g0/l5 mem=fb08b2af7d4f led=8a3be3aa5620
64 toggle p/g1>p/g1/l8 mem=fb08b2af7d4f led=8a3be3aa5620
65 born p/g1>p/g1/l10 true mem=fb08b2af7d4f led=2d9053b00b2f
66 schedule p delegated 6 mem=8514f4d99c11 led=b2a346112d36
67 schedule p nothing mem=8514f4d99c11 led=b2a346112d36
68 toggle p>p/g1 mem=8514f4d99c11 led=b2a346112d36
69 schedule p/g1 delegated 2 mem=8221c757acf4 led=77355a8809ae
70 toggle p/g1>p/g1/l7 mem=8221c757acf4 led=77355a8809ae
71 close p/g1>p/g1/l8 true mem=8221c757acf4 led=5811d8d44bbf
72 toggle p/g0>p/g0/l3 mem=8221c757acf4 led=5811d8d44bbf
73 toggle p/g1>p/g1/l10 mem=8221c757acf4 led=5811d8d44bbf
74 mint true mem=8221c757acf4 led=5811d8d44bbf
75 restart mem=8221c757acf4 led=5811d8d44bbf
76 toggle p/g0>p/g0/l3 mem=8221c757acf4 led=5811d8d44bbf
77 born p/g0>p/g0/l11 true mem=8221c757acf4 led=3242f5383b9c
78 close p/g1>p/g1/l7 true mem=8221c757acf4 led=c11eaf202445
79 schedule p/g1 delegated 2 mem=450233e21343 led=d27b970c80d4
80 mint true mem=450233e21343 led=d27b970c80d4
81 close p/g1>p/g1/l9 true mem=450233e21343 led=301fc98f133a
82 schedule p delegated 6 mem=14100354109f led=5429a4f33d1b
83 schedule p nothing mem=14100354109f led=5429a4f33d1b
84 spend p/g0>p/g0/l0 true mem=14100354109f led=5429a4f33d1b
85 toggle p/g1>p/g1/l9 mem=14100354109f led=5429a4f33d1b
86 release p/g0>p/g0/l0 true mem=14100354109f led=5429a4f33d1b
87 mint true mem=14100354109f led=5429a4f33d1b
88 mint true mem=14100354109f led=5429a4f33d1b
89 schedule p/g0 nothing mem=de6d97a7ba70 led=5429a4f33d1b
90 schedule p delegated 2 mem=6fe120e1cb80 led=81736792419c
91 restart mem=6fe120e1cb80 led=81736792419c
92 spend p/g0>p/g0/l3 false mem=6fe120e1cb80 led=81736792419c
93 born p/g1>p/g1/l12 true mem=6fe120e1cb80 led=5231bfbfee02
94 spend p/g0>p/g0/l3 false mem=6fe120e1cb80 led=5231bfbfee02
95 schedule p/g1 nothing mem=3a3c871d8452 led=5231bfbfee02
96 mint true mem=3a3c871d8452 led=5231bfbfee02
97 born p/g1>p/g1/l13 true mem=3a3c871d8452 led=ecaebb0c954b
98 born p/g1>p/g1/l14 true mem=3a3c871d8452 led=4490a3d94033
99 mint true mem=3a3c871d8452 led=4490a3d94033
100 schedule p/g0 nothing mem=3a3c871d8452 led=4490a3d94033
101 spend p/g1>p/g1/l7 false mem=3a3c871d8452 led=4490a3d94033
102 schedule p delegated 3 mem=d6eb25d5c7c7 led=ddede1f6be60
103 spend p/g0>p/g0/l3 false mem=d6eb25d5c7c7 led=ddede1f6be60
104 toggle p/g0>p/g0/l4 mem=d6eb25d5c7c7 led=ddede1f6be60
105 schedule p/g0 delegated 1 mem=8d14186ac14f led=9aec30e77f3f
106 restart mem=8d14186ac14f led=9aec30e77f3f
107 schedule p/g1 nothing mem=82bd6c53638e led=9aec30e77f3f
108 schedule p nothing mem=82bd6c53638e led=9aec30e77f3f
109 mint true mem=82bd6c53638e led=9aec30e77f3f
110 schedule p/g1 nothing mem=82bd6c53638e led=9aec30e77f3f
111 toggle p/g1>p/g1/l9 mem=82bd6c53638e led=9aec30e77f3f
112 spend p/g1>p/g1/l13 false mem=82bd6c53638e led=9aec30e77f3f
113 schedule p/g1 nothing mem=82bd6c53638e led=9aec30e77f3f
114 spend p/g1>p/g1/l7 false mem=82bd6c53638e led=9aec30e77f3f
115 born p/g1>p/g1/l15 true mem=82bd6c53638e led=04c7b921b0d0
116 restart mem=82bd6c53638e led=04c7b921b0d0
117 schedule p delegated 1 mem=eea8c1b82c4f led=e4b46e1c8208
118 mint true mem=eea8c1b82c4f led=e4b46e1c8208
119 mint true mem=eea8c1b82c4f led=e4b46e1c8208
    """,
)
